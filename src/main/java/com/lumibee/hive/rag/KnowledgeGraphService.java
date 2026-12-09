package com.lumibee.hive.rag;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lumibee.hive.mapper.RagEntityEdgeMapper;
import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.RagEntityEdge;
import com.lumibee.hive.model.RagParentChunk;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Light GraphRAG 轻量级知识图谱服务：
 * 1. 入库时从父级切片抽取技术实体与因果/解决/实现关系三元组，持久化至 rag_entity_edges
 * 2. 检索时通过 1-hop / 2-hop 子图扩散定位跨文档关联切片，补足纯向量召回在多跳推理上的盲区
 */
@Service
@Log4j2
public class KnowledgeGraphService {

    private static final int MAX_ENTITIES_PER_CHUNK = 7;
    private static final Pattern ANNOTATION_PATTERN = Pattern.compile("@[A-Za-z_][A-Za-z0-9_]{2,}");
    private static final Pattern CAMEL_IDENT_PATTERN = Pattern.compile("\\b[A-Z][a-zA-Z0-9]{2,}(?:[A-Z][a-zA-Z0-9]+)+\\b");
    private static final Pattern TECH_ACRONYM_PATTERN = Pattern.compile(
            "\\b(Redis|Redisson|MySQL|Elasticsearch|Spring\\s*Boot|Spring\\s*Security|Spring\\s*AI|MyBatis-Plus|JWT|Docker|JVM|CORS|WAF|SSE|RRF|HNSW|BM25|OAuth2|Flyway|Jackson|OkHttp|RDB|AOF|HPA|Kubernetes|Rust|PyTorch)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> ZH_DOMAIN_TERMS = List.of(
            "分布式锁", "哨兵模式", "集群模式", "主从复制", "缓存击穿", "缓存穿透", "缓存雪崩",
            "持久化", "同源策略", "代理模式", "适配器模式", "竞态条件", "多数据源",
            "类加载器", "垃圾回收", "索引优化", "过滤器链", "向量检索", "混合检索", "重排序",
            "序列化", "反序列化", "逻辑过期", "互斥锁", "自动续期", "双写一致性", "读写分离");

    private final ObjectProvider<RagEntityEdgeMapper> edgeMapperProvider;
    private final ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider;

    public KnowledgeGraphService(
            ObjectProvider<RagEntityEdgeMapper> edgeMapperProvider,
            ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider) {
        this.edgeMapperProvider = edgeMapperProvider;
        this.parentChunkMapperProvider = parentChunkMapperProvider;
    }

    public void indexDocumentGraph(Long userId, String sourceFilename, List<MarkdownSectionSplitter.ParentChunk> parents) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || userId == null || sourceFilename == null || parents == null || parents.isEmpty()) {
            return;
        }
        try {
            deleteDocumentGraph(userId, sourceFilename);
            LocalDateTime now = LocalDateTime.now();
            for (MarkdownSectionSplitter.ParentChunk parent : parents) {
                List<String> entities = extractEntities(parent.content());
                if (entities.size() < 2) {
                    continue;
                }
                String relation = inferRelation(parent.content());
                int capped = Math.min(MAX_ENTITIES_PER_CHUNK, entities.size());
                int inserted = 0;
                for (int i = 0; i < capped && inserted < 15; i++) {
                    for (int j = i + 1; j < capped && inserted < 15; j++) {
                        RagEntityEdge edge = new RagEntityEdge();
                        edge.setUserId(userId);
                        edge.setSourceEntity(entities.get(i));
                        edge.setRelation(relation);
                        edge.setTargetEntity(entities.get(j));
                        edge.setSourceFilename(sourceFilename);
                        edge.setParentKey(parent.parentKey());
                        edge.setWeight(relation.equals("CO_OCCURS") ? 1.0 : 1.35);
                        edge.setGmtCreate(now);
                        edgeMapper.insert(edge);
                        inserted++;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("构建文档轻量知识图谱跳过: {}", e.getMessage());
        }
    }

    public void deleteDocumentGraph(Long userId, String sourceFilename) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || userId == null || sourceFilename == null || sourceFilename.isBlank()) {
            return;
        }
        try {
            edgeMapper.delete(new LambdaQueryWrapper<RagEntityEdge>()
                    .eq(RagEntityEdge::getUserId, userId)
                    .eq(RagEntityEdge::getSourceFilename, sourceFilename));
        } catch (Exception e) {
            log.debug("清理文档知识图谱跳过: {}", e.getMessage());
        }
    }

    /**
     * 基于 1-hop / 2-hop 子图扩散检索跨文档关联父级切片。
     */
    public List<Document> expandMultiHopContext(Long userId, String query, String fileName, int limit) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        RagParentChunkMapper parentMapper = parentChunkMapperProvider != null ? parentChunkMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || parentMapper == null || userId == null || query == null || query.isBlank()) {
            return List.of();
        }

        List<String> seeds = extractEntities(query);
        if (seeds.isEmpty()) {
            return List.of();
        }

        try {
            List<RagEntityEdge> hop1 = queryEdgesByEntities(edgeMapper, userId, seeds, fileName, 80);
            if (hop1.isEmpty()) {
                return List.of();
            }

            Map<String, Double> parentScore = new HashMap<>();
            Map<String, Set<String>> parentMatchedEntities = new HashMap<>();
            Set<String> seedSet = new HashSet<>(seeds);
            Set<String> hop1Neighbors = new LinkedHashSet<>();

            for (RagEntityEdge edge : hop1) {
                double w = (edge.getWeight() != null ? edge.getWeight() : 1.0) * 1.5;
                if (edge.getParentKey() != null) {
                    parentScore.merge(edge.getParentKey(), w, Double::sum);
                    parentMatchedEntities.computeIfAbsent(edge.getParentKey(), k -> new HashSet<>())
                            .add(edge.getSourceEntity());
                    parentMatchedEntities.get(edge.getParentKey()).add(edge.getTargetEntity());
                }
                if (!seedSet.contains(edge.getSourceEntity())) {
                    hop1Neighbors.add(edge.getSourceEntity());
                }
                if (!seedSet.contains(edge.getTargetEntity())) {
                    hop1Neighbors.add(edge.getTargetEntity());
                }
            }

            if (!hop1Neighbors.isEmpty()) {
                List<String> hop2Seeds = hop1Neighbors.stream().limit(6).toList();
                List<RagEntityEdge> hop2 = queryEdgesByEntities(edgeMapper, userId, hop2Seeds, fileName, 60);
                for (RagEntityEdge edge : hop2) {
                    if (edge.getParentKey() != null) {
                        double w = (edge.getWeight() != null ? edge.getWeight() : 1.0) * 0.7;
                        parentScore.merge(edge.getParentKey(), w, Double::sum);
                    }
                }
            }

            if (parentScore.isEmpty()) {
                return List.of();
            }

            List<String> rankedKeys = parentScore.entrySet().stream()
                    .sorted((a, b) -> {
                        int entCmp = Integer.compare(
                                parentMatchedEntities.getOrDefault(b.getKey(), Set.of()).size(),
                                parentMatchedEntities.getOrDefault(a.getKey(), Set.of()).size());
                        return entCmp != 0 ? entCmp : Double.compare(b.getValue(), a.getValue());
                    })
                    .limit(Math.max(1, limit))
                    .map(Map.Entry::getKey)
                    .toList();

            List<RagParentChunk> chunks = parentMapper.selectList(
                    new LambdaQueryWrapper<RagParentChunk>().in(RagParentChunk::getParentKey, rankedKeys));
            if (chunks == null || chunks.isEmpty()) {
                return List.of();
            }

            Map<String, RagParentChunk> byKey = new HashMap<>();
            for (RagParentChunk chunk : chunks) {
                byKey.put(chunk.getParentKey(), chunk);
            }

            List<Document> docs = new ArrayList<>();
            for (String key : rankedKeys) {
                RagParentChunk p = byKey.get(key);
                if (p == null) {
                    continue;
                }
                Map<String, Object> meta = new HashMap<>();
                meta.put("user_id", String.valueOf(p.getUserId()));
                meta.put("source_filename", p.getSourceFilename());
                meta.put("doc_type", p.getDocType());
                meta.put("parent_key", p.getParentKey());
                meta.put("graph_hop", true);
                if (p.getSectionTitle() != null) meta.put("section_title", p.getSectionTitle());
                if (p.getPageNumber() != null) meta.put("page_number", p.getPageNumber());
                if (p.getArticleId() != null) meta.put("article_id", p.getArticleId());

                docs.add(Document.builder()
                        .id(p.getParentKey())
                        .text(p.getContent())
                        .metadata(meta)
                        .score(parentScore.getOrDefault(key, 1.0))
                        .build());
            }
            return docs;
        } catch (Exception e) {
            log.debug("KnowledgeGraph 多跳检索跳过: {}", e.getMessage());
            return List.of();
        }
    }

    public Map<String, Object> getUserGraphSummary(Long userId, int edgeLimit) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || userId == null) {
            return Map.of("nodes", List.of(), "edges", List.of(), "edgeCount", 0);
        }
        int safeLimit = Math.max(10, Math.min(200, edgeLimit));
        List<RagEntityEdge> rows = edgeMapper.selectList(
                new LambdaQueryWrapper<RagEntityEdge>()
                        .eq(RagEntityEdge::getUserId, userId)
                        .orderByDesc(RagEntityEdge::getWeight)
                        .orderByDesc(RagEntityEdge::getId)
                        .last("LIMIT " + safeLimit));
        if (rows == null || rows.isEmpty()) {
            return Map.of("nodes", List.of(), "edges", List.of(), "edgeCount", 0);
        }

        Map<String, Integer> nodeDegree = new LinkedHashMap<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Set<String> seenPairs = new HashSet<>();

        for (RagEntityEdge r : rows) {
            nodeDegree.merge(r.getSourceEntity(), 1, Integer::sum);
            nodeDegree.merge(r.getTargetEntity(), 1, Integer::sum);
            String dedupKey = r.getSourceEntity() + "|" + r.getRelation() + "|" + r.getTargetEntity();
            if (seenPairs.add(dedupKey)) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("source", r.getSourceEntity());
                e.put("target", r.getTargetEntity());
                e.put("relation", r.getRelation());
                e.put("sourceFilename", r.getSourceFilename());
                e.put("weight", r.getWeight());
                edges.add(e);
            }
        }

        List<Map<String, Object>> nodes = nodeDegree.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(40)
                .map(entry -> {
                    Map<String, Object> n = new LinkedHashMap<>();
                    n.put("id", entry.getKey());
                    n.put("degree", entry.getValue());
                    return n;
                })
                .toList();

        return Map.of(
                "nodes", nodes,
                "edges", edges,
                "edgeCount", edges.size());
    }

    public List<String> extractEntities(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Set<String> entities = new LinkedHashSet<>();

        Matcher annoMatcher = ANNOTATION_PATTERN.matcher(text);
        while (annoMatcher.find()) {
            entities.add(annoMatcher.group().toLowerCase(Locale.ROOT));
        }
        Matcher camelMatcher = CAMEL_IDENT_PATTERN.matcher(text);
        while (camelMatcher.find()) {
            entities.add(camelMatcher.group().toLowerCase(Locale.ROOT));
        }
        Matcher techMatcher = TECH_ACRONYM_PATTERN.matcher(text);
        while (techMatcher.find()) {
            entities.add(techMatcher.group().replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT));
        }
        for (String term : ZH_DOMAIN_TERMS) {
            if (text.contains(term)) {
                entities.add(term);
            }
        }

        return new ArrayList<>(entities);
    }

    String inferRelation(String text) {
        if (text == null) {
            return "CO_OCCURS";
        }
        if (text.contains("导致") || text.contains("引发") || text.contains("异常") || text.contains("报错")) {
            return "CAUSES";
        }
        if (text.contains("解决") || text.contains("防护") || text.contains("修复") || text.contains("防止")) {
            return "SOLVES";
        }
        if (text.contains("基于") || text.contains("实现") || text.contains("采用")) {
            return "IMPLEMENTS";
        }
        return "CO_OCCURS";
    }

    private List<RagEntityEdge> queryEdgesByEntities(
            RagEntityEdgeMapper mapper,
            Long userId,
            List<String> entities,
            String fileName,
            int limit) {
        LambdaQueryWrapper<RagEntityEdge> wrapper = new LambdaQueryWrapper<RagEntityEdge>()
                .eq(RagEntityEdge::getUserId, userId)
                .and(w -> w.in(RagEntityEdge::getSourceEntity, entities).or().in(RagEntityEdge::getTargetEntity, entities));
        if (fileName != null && !fileName.isBlank()) {
            wrapper.eq(RagEntityEdge::getSourceFilename, fileName);
        }
        wrapper.orderByDesc(RagEntityEdge::getWeight).last("LIMIT " + limit);
        List<RagEntityEdge> res = mapper.selectList(wrapper);
        return res != null ? res : List.of();
    }
}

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
import org.springframework.transaction.annotation.Transactional;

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
 * 基于领域词典与句法触发词的轻量级技术实体关系图索引：
 * 1. 入库时从父级切片按预定义技术实体词典与句内因果/解决/实现触发词抽取关系三元组（零入库 Token 成本），持久化至 rag_entity_edges
 * 2. 检索时通过 1-hop / 2-hop 子图扩散定位跨文档关联切片，以毫秒级延迟补足纯向量召回在多跳推理上的盲区
 */
@Service
@Log4j2
public class KnowledgeGraphService {

    private static final int MAX_ENTITIES_PER_CHUNK = 7;
    private static final int MAX_EDGES_PER_PARENT = 15;
    private static final int EDGE_INSERT_BATCH_SIZE = 200;
    private static final Pattern SENTENCE_SPLIT_PATTERN = Pattern.compile("[。！？!?；;\\r\\n]+");
    private static final Pattern ANNOTATION_PATTERN = Pattern.compile("@[A-Za-z_][A-Za-z0-9_]{2,}");
    private static final Pattern CAMEL_IDENT_PATTERN = Pattern.compile("\\b[A-Z][a-zA-Z0-9]{2,}(?:[A-Z][a-zA-Z0-9]+)+\\b");
    private static final Pattern BACKTICK_CODE_PATTERN = Pattern.compile("`([^`\\r\\n]{2,32})`");
    private static final Pattern UPPER_OR_HYPHEN_TECH_PATTERN = Pattern.compile(
            "\\b(?:[A-Z][A-Z0-9_]{1,15}(?:-[A-Z0-9]{1,10})*|[A-Za-z]{2,}-[A-Za-z0-9_-]{2,22})\\b");
    private static final Pattern ZH_OPEN_TECH_PHRASE_PATTERN = Pattern.compile(
            "([\\u4e00-\\u9fa5]{1,5}(?:模式|机制|协议|算法|架构|缓存|索引|拦截器|过滤器链|过滤器|加载器|连接池|线程池|事务|切片|向量|图谱|网关|寄存器|传感器|功耗|重连|队列|集群|哨兵|持久化|序列化|分布式锁|互斥锁|代理))");
    private static final Pattern ZH_LEADING_STOP_PATTERN = Pattern.compile(
            "^(?:的|了|和|与|在|是|把|将|对|从|中|等|及|或|个|种|该|本|各|其|为|配合|使用|通过|基于|采用|预防)+");
    private static final Set<String> UPPER_STOP_WORDS = Set.of(
            "GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH",
            "NULL", "TRUE", "FALSE", "THE", "AND", "FOR", "WITH", "FROM",
            "INTO", "THIS", "THAT", "UTF-8", "TODO", "NOTE", "INFO", "WARN", "ERROR");
    private static final Pattern TECH_ACRONYM_PATTERN = Pattern.compile(
            "\\b(Redis|Redisson|MySQL|Elasticsearch|Spring\\s*Boot|Spring\\s*Security|Spring\\s*AI|MyBatis-Plus|JWT|Docker|JVM|CORS|WAF|SSE|RRF|HNSW|BM25|OAuth2|Flyway|Jackson|OkHttp|RDB|AOF|HPA|Kubernetes|Rust|PyTorch|MQTT|CoAP|Modbus|LwM2M|WebSocket|TCP|UDP|HTTP|ESP32|STM32|LoRa|ZigBee|BLE|Protobuf|gRPC|Kafka|Nginx)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> ZH_DOMAIN_TERMS = List.of(
            "分布式锁", "哨兵模式", "集群模式", "主从复制", "缓存击穿", "缓存穿透", "缓存雪崩",
            "持久化", "同源策略", "代理模式", "适配器模式", "竞态条件", "多数据源",
            "类加载器", "垃圾回收", "索引优化", "过滤器链", "向量检索", "混合检索", "重排序",
            "序列化", "反序列化", "逻辑过期", "互斥锁", "自动续期", "双写一致性", "读写分离",
            "边缘计算", "物联网", "传感器", "消息队列", "心跳机制", "断线重连",
            "服务质量", "数据采集", "低功耗", "通信协议");
    private static final List<String> CAUSES_TRIGGERS = List.of("导致", "引发", "引起", "造成", "产生", "出现", "触发", "异常", "报错");
    private static final List<String> SOLVES_TRIGGERS = List.of("解决", "防护", "修复", "防止", "避免", "缓解", "消除", "治理");
    private static final List<String> IMPLEMENTS_TRIGGERS = List.of("基于", "实现", "采用", "通过", "借助", "依托");

    private final ObjectProvider<RagEntityEdgeMapper> edgeMapperProvider;
    private final ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider;

    public KnowledgeGraphService(
            ObjectProvider<RagEntityEdgeMapper> edgeMapperProvider,
            ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider) {
        this.edgeMapperProvider = edgeMapperProvider;
        this.parentChunkMapperProvider = parentChunkMapperProvider;
    }

    @Transactional(rollbackFor = Exception.class)
    public void indexDocumentGraph(Long userId, String sourceFilename, List<MarkdownSectionSplitter.ParentChunk> parents) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || userId == null || sourceFilename == null || parents == null || parents.isEmpty()) {
            return;
        }
        try {
            deleteDocumentGraph(userId, sourceFilename);
            LocalDateTime now = LocalDateTime.now();
            List<RagEntityEdge> pendingEdges = new ArrayList<>();
            for (MarkdownSectionSplitter.ParentChunk parent : parents) {
                Map<String, RagEntityEdge> dedupEdges = extractParentEdges(
                        userId, sourceFilename, parent.parentKey(), parent.content(), now);
                int addedForParent = 0;
                for (RagEntityEdge edge : dedupEdges.values()) {
                    if (addedForParent >= MAX_EDGES_PER_PARENT) {
                        break;
                    }
                    pendingEdges.add(edge);
                    addedForParent++;
                }
            }
            for (int start = 0; start < pendingEdges.size(); start += EDGE_INSERT_BATCH_SIZE) {
                int end = Math.min(pendingEdges.size(), start + EDGE_INSERT_BATCH_SIZE);
                edgeMapper.insertBatch(pendingEdges.subList(start, end));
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
     * 基于 1-hop / 2-hop 子图扩散检索跨文档关联父级切片，并引入 Entity IDF 衰减抑制高频泛词霸榜。
     */
    public List<Document> expandMultiHopContext(Long userId, String query, String fileName, int limit) {
        return expandMultiHopContext(userId, query, fileName, limit, false);
    }

    public List<Document> expandMultiHopContext(
            Long userId, String query, String fileName, int limit, boolean includeCommunity) {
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
            List<RagEntityEdge> hop1 = queryEdgesByEntities(edgeMapper, userId, seeds, fileName, 80, includeCommunity);
            if (hop1.isEmpty()) {
                return List.of();
            }

            Map<String, Set<String>> entityDocFreq = new HashMap<>();
            for (RagEntityEdge edge : hop1) {
                if (edge.getSourceFilename() == null) {
                    continue;
                }
                if (edge.getSourceEntity() != null) {
                    entityDocFreq.computeIfAbsent(edge.getSourceEntity(), k -> new HashSet<>())
                            .add(edge.getSourceFilename());
                }
                if (edge.getTargetEntity() != null) {
                    entityDocFreq.computeIfAbsent(edge.getTargetEntity(), k -> new HashSet<>())
                            .add(edge.getSourceFilename());
                }
            }

            Map<String, Double> parentScore = new HashMap<>();
            Map<String, Set<String>> parentMatchedEntities = new HashMap<>();
            Set<String> seedSet = new HashSet<>(seeds);
            Map<String, Double> neighborIdf = new LinkedHashMap<>();

            for (RagEntityEdge edge : hop1) {
                double srcIdf = computeEntityIdf(entityDocFreq.get(edge.getSourceEntity()));
                double dstIdf = computeEntityIdf(entityDocFreq.get(edge.getTargetEntity()));
                double avgIdf = 0.5 * (srcIdf + dstIdf);
                double w = (edge.getWeight() != null ? edge.getWeight() : 1.0) * 1.5 * avgIdf;
                if (edge.getParentKey() != null) {
                    parentScore.merge(edge.getParentKey(), w, Double::sum);
                    parentMatchedEntities.computeIfAbsent(edge.getParentKey(), k -> new HashSet<>())
                            .add(edge.getSourceEntity());
                    parentMatchedEntities.get(edge.getParentKey()).add(edge.getTargetEntity());
                }
                if (edge.getSourceEntity() != null && !seedSet.contains(edge.getSourceEntity())) {
                    neighborIdf.putIfAbsent(edge.getSourceEntity(), srcIdf);
                }
                if (edge.getTargetEntity() != null && !seedSet.contains(edge.getTargetEntity())) {
                    neighborIdf.putIfAbsent(edge.getTargetEntity(), dstIdf);
                }
            }

            if (!neighborIdf.isEmpty()) {
                List<String> hop2Seeds = neighborIdf.entrySet().stream()
                        .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                        .limit(6)
                        .map(Map.Entry::getKey)
                        .toList();
                List<RagEntityEdge> hop2 = queryEdgesByEntities(edgeMapper, userId, hop2Seeds, fileName, 60, includeCommunity);
                for (RagEntityEdge edge : hop2) {
                    if (edge.getParentKey() != null) {
                        double avgIdf = 0.5 * (computeEntityIdf(entityDocFreq.get(edge.getSourceEntity()))
                                + computeEntityIdf(entityDocFreq.get(edge.getTargetEntity())));
                        double w = (edge.getWeight() != null ? edge.getWeight() : 1.0) * 0.7 * avgIdf;
                        parentScore.merge(edge.getParentKey(), w, Double::sum);
                        Set<String> matchedSet = parentMatchedEntities.computeIfAbsent(edge.getParentKey(), k -> new HashSet<>());
                        if (edge.getSourceEntity() != null) {
                            matchedSet.add(edge.getSourceEntity());
                        }
                        if (edge.getTargetEntity() != null) {
                            matchedSet.add(edge.getTargetEntity());
                        }
                    }
                }
            }

            if (parentScore.isEmpty()) {
                return List.of();
            }

            boolean preferMultiEntityBridges = seeds.size() >= 2 && parentScore.keySet().stream()
                    .anyMatch(k -> parentMatchedEntities.getOrDefault(k, Set.of()).size() >= 2);

            List<String> rankedKeys = parentScore.entrySet().stream()
                    .filter(e -> !preferMultiEntityBridges
                            || parentMatchedEntities.getOrDefault(e.getKey(), Set.of()).size() >= 2)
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

    /**
     * 基于存量父级切片表离线重建用户全部文档的实体关系图谱（零 Embedding Token 消耗）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> rebuildUserGraphFromParentChunks(Long userId) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        RagParentChunkMapper parentMapper = parentChunkMapperProvider != null ? parentChunkMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || parentMapper == null || userId == null) {
            return Map.of("documentsReindexed", 0, "totalEdges", 0);
        }

        List<RagParentChunk> chunks = parentMapper.selectList(
                new LambdaQueryWrapper<RagParentChunk>()
                        .eq(RagParentChunk::getUserId, userId)
                        .orderByAsc(RagParentChunk::getSourceFilename)
                        .orderByAsc(RagParentChunk::getChunkOrder));
        if (chunks == null || chunks.isEmpty()) {
            return Map.of("documentsReindexed", 0, "totalEdges", 0);
        }

        Map<String, List<MarkdownSectionSplitter.ParentChunk>> bySource = new LinkedHashMap<>();
        for (RagParentChunk row : chunks) {
            if (row.getSourceFilename() == null || row.getContent() == null) {
                continue;
            }
            bySource.computeIfAbsent(row.getSourceFilename(), k -> new ArrayList<>())
                    .add(new MarkdownSectionSplitter.ParentChunk(
                            row.getParentKey(),
                            row.getSectionTitle(),
                            row.getPageNumber(),
                            row.getChunkOrder() != null ? row.getChunkOrder() : 0,
                            row.getContent()));
        }

        edgeMapper.delete(new LambdaQueryWrapper<RagEntityEdge>().eq(RagEntityEdge::getUserId, userId));
        LocalDateTime now = LocalDateTime.now();
        List<RagEntityEdge> allEdges = new ArrayList<>();
        for (Map.Entry<String, List<MarkdownSectionSplitter.ParentChunk>> entry : bySource.entrySet()) {
            String sourceName = entry.getKey();
            for (MarkdownSectionSplitter.ParentChunk parent : entry.getValue()) {
                Map<String, RagEntityEdge> dedupEdges = extractParentEdges(
                        userId, sourceName, parent.parentKey(), parent.content(), now);
                int addedForParent = 0;
                for (RagEntityEdge edge : dedupEdges.values()) {
                    if (addedForParent >= MAX_EDGES_PER_PARENT) {
                        break;
                    }
                    allEdges.add(edge);
                    addedForParent++;
                }
            }
        }
        for (int start = 0; start < allEdges.size(); start += EDGE_INSERT_BATCH_SIZE) {
            int end = Math.min(allEdges.size(), start + EDGE_INSERT_BATCH_SIZE);
            edgeMapper.insertBatch(allEdges.subList(start, end));
        }

        return Map.of(
                "documentsReindexed", bySource.size(),
                "totalEdges", allEdges.size());
    }

    private double computeEntityIdf(Set<String> docs) {
        int df = docs != null ? docs.size() : 1;
        return 1.0 / (1.0 + Math.log1p(Math.max(0, df - 1)));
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
        Matcher codeMatcher = BACKTICK_CODE_PATTERN.matcher(text);
        while (codeMatcher.find()) {
            String sym = codeMatcher.group(1).trim();
            if (!sym.contains(" ") && !sym.matches("^[\\d._-]+$")) {
                entities.add(sym.toLowerCase(Locale.ROOT));
            }
        }
        Matcher upperMatcher = UPPER_OR_HYPHEN_TECH_PATTERN.matcher(text);
        while (upperMatcher.find()) {
            String token = upperMatcher.group().trim();
            String upper = token.toUpperCase(Locale.ROOT);
            if (!UPPER_STOP_WORDS.contains(upper) && !token.matches("^[0-9-]+$")) {
                entities.add(token.toLowerCase(Locale.ROOT));
            }
        }
        for (String term : ZH_DOMAIN_TERMS) {
            if (text.contains(term)) {
                entities.add(term);
            }
        }
        Matcher zhOpenMatcher = ZH_OPEN_TECH_PHRASE_PATTERN.matcher(text);
        while (zhOpenMatcher.find()) {
            String cleaned = ZH_LEADING_STOP_PATTERN.matcher(zhOpenMatcher.group(1)).replaceFirst("");
            if (cleaned.length() >= 3 && cleaned.length() <= 8) {
                entities.add(cleaned);
            }
        }

        return new ArrayList<>(entities);
    }

    String inferRelation(String text) {
        if (text == null) {
            return "CO_OCCURS";
        }
        if (containsAny(text, CAUSES_TRIGGERS)) {
            return "CAUSES";
        }
        if (containsAny(text, SOLVES_TRIGGERS)) {
            return "SOLVES";
        }
        if (containsAny(text, IMPLEMENTS_TRIGGERS)) {
            return "IMPLEMENTS";
        }
        return "CO_OCCURS";
    }

    private Map<String, RagEntityEdge> extractParentEdges(
            Long userId,
            String sourceFilename,
            String parentKey,
            String content,
            LocalDateTime now) {
        Map<String, RagEntityEdge> dedupEdges = new LinkedHashMap<>();
        if (content == null || content.isBlank()) {
            return dedupEdges;
        }

        String[] sentences = SENTENCE_SPLIT_PATTERN.split(content);
        for (String sentence : sentences) {
            String trimmed = sentence.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            List<String> sentEntities = extractEntities(trimmed);
            if (sentEntities.size() < 2) {
                continue;
            }
            String lowerSent = trimmed.toLowerCase(Locale.ROOT);
            int capped = Math.min(MAX_ENTITIES_PER_CHUNK, sentEntities.size());
            for (int i = 0; i < capped; i++) {
                for (int j = i + 1; j < capped; j++) {
                    String e1 = sentEntities.get(i);
                    String e2 = sentEntities.get(j);
                    DirectionalRelation dir = inferSentencePairRelation(lowerSent, e1, e2);
                    double weight = "CO_OCCURS".equals(dir.relation()) ? 1.0 : 1.35;
                    putEdgeIfStronger(
                            dedupEdges, userId, sourceFilename, parentKey,
                            dir.source(), dir.relation(), dir.target(), weight, now);
                }
            }
        }

        if (dedupEdges.isEmpty()) {
            List<String> fallbackEntities = extractEntities(content);
            int capped = Math.min(3, fallbackEntities.size());
            for (int i = 0; i < capped; i++) {
                for (int j = i + 1; j < capped; j++) {
                    putEdgeIfStronger(
                            dedupEdges, userId, sourceFilename, parentKey,
                            fallbackEntities.get(i), "CO_OCCURS", fallbackEntities.get(j), 0.8, now);
                }
            }
        }
        return dedupEdges;
    }

    private DirectionalRelation inferSentencePairRelation(String lowerSentence, String e1, String e2) {
        int pos1 = lowerSentence.indexOf(e1);
        int pos2 = lowerSentence.indexOf(e2);
        String first = (pos1 >= 0 && pos2 >= 0 && pos2 < pos1) ? e2 : e1;
        String second = first.equals(e1) ? e2 : e1;
        int start = Math.min(Math.max(0, pos1), Math.max(0, pos2));
        int end = Math.max(pos1, pos2);
        String between = (pos1 >= 0 && pos2 >= 0 && end > start)
                ? lowerSentence.substring(start, end)
                : lowerSentence;

        if (containsAny(between, CAUSES_TRIGGERS)) {
            return new DirectionalRelation(first, "CAUSES", second);
        }
        if (containsAny(between, SOLVES_TRIGGERS)) {
            return new DirectionalRelation(first, "SOLVES", second);
        }
        if (containsAny(between, IMPLEMENTS_TRIGGERS)) {
            return new DirectionalRelation(first, "IMPLEMENTS", second);
        }
        return new DirectionalRelation(first, "CO_OCCURS", second);
    }

    private void putEdgeIfStronger(
            Map<String, RagEntityEdge> dedupEdges,
            Long userId,
            String sourceFilename,
            String parentKey,
            String sourceEntity,
            String relation,
            String targetEntity,
            double weight,
            LocalDateTime now) {
        String key = sourceEntity + "|" + relation + "|" + targetEntity;
        RagEntityEdge existing = dedupEdges.get(key);
        if (existing != null && existing.getWeight() != null && existing.getWeight() >= weight) {
            return;
        }
        RagEntityEdge edge = new RagEntityEdge();
        edge.setUserId(userId);
        edge.setSourceEntity(sourceEntity);
        edge.setRelation(relation);
        edge.setTargetEntity(targetEntity);
        edge.setSourceFilename(sourceFilename);
        edge.setParentKey(parentKey);
        edge.setWeight(weight);
        edge.setGmtCreate(now);
        dedupEdges.put(key, edge);
    }

    private boolean containsAny(String text, List<String> triggers) {
        for (String trigger : triggers) {
            if (text.contains(trigger)) {
                return true;
            }
        }
        return false;
    }

    private record DirectionalRelation(String source, String relation, String target) {
    }

    private List<RagEntityEdge> queryEdgesByEntities(
            RagEntityEdgeMapper mapper,
            Long userId,
            List<String> entities,
            String fileName,
            int limit,
            boolean includeCommunity) {
        LambdaQueryWrapper<RagEntityEdge> wrapper = new LambdaQueryWrapper<RagEntityEdge>();
        if (includeCommunity) {
            wrapper.and(w -> w.eq(RagEntityEdge::getUserId, userId)
                    .or()
                    .like(RagEntityEdge::getParentKey, ":article:"));
        } else {
            wrapper.eq(RagEntityEdge::getUserId, userId);
        }
        wrapper.and(w -> w.in(RagEntityEdge::getSourceEntity, entities).or().in(RagEntityEdge::getTargetEntity, entities));
        if (fileName != null && !fileName.isBlank()) {
            wrapper.eq(RagEntityEdge::getSourceFilename, fileName);
        }
        wrapper.orderByDesc(RagEntityEdge::getWeight).last("LIMIT " + limit);
        List<RagEntityEdge> res = mapper.selectList(wrapper);
        return res != null ? res : List.of();
    }
}

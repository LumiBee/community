package com.lumibee.hive.rag;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lumibee.hive.mapper.RagEntityEdgeMapper;
import com.lumibee.hive.mapper.RagEntityStatsMapper;
import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.RagEntityEdge;
import com.lumibee.hive.model.RagEntityStats;
import com.lumibee.hive.model.RagParentChunk;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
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
 * 物联网领域轻量知识图谱与异构二分图个性化 PageRank（PPR）检索服务：
 * 1. 入库时抽取归一化技术实体与关系边写入 rag_entity_edges（含 doc_type），并维护全局实体 DF 表 rag_entity_stats
 * 2. 检索时在实体-父块二分图上运行 PPR（α=0.25, β=0.5, ε=1e-5, Tmax=20），直接输出 parent_key -> pprScore 供父级 RRF 融合
 */
@Service
@Log4j2
public class KnowledgeGraphService {

    private static final int MAX_ENTITIES_PER_CHUNK = 8;
    private static final int MAX_EDGES_PER_PARENT = 16;
    private static final int EDGE_INSERT_BATCH_SIZE = 200;

    static final double PPR_ALPHA = 0.25;
    static final double PPR_BETA = 0.50;
    static final double PPR_EPSILON = 1e-5;
    static final int PPR_MAX_ITER = 20;

    private static final Pattern SENTENCE_SPLIT_PATTERN = Pattern.compile("[。！？!?；;\\r\\n]+");
    private static final Pattern ANNOTATION_PATTERN = Pattern.compile("@[A-Za-z_][A-Za-z0-9_]{2,}");
    private static final Pattern CAMEL_IDENT_PATTERN = Pattern.compile("\\b[A-Z][a-zA-Z0-9]{2,}(?:[A-Z][a-zA-Z0-9]+)+\\b");
    private static final Pattern BACKTICK_CODE_PATTERN = Pattern.compile("`([^`\\r\\n]{2,32})`");
    private static final Pattern UPPER_OR_HYPHEN_TECH_PATTERN = Pattern.compile(
            "\\b(?:[A-Z][A-Z0-9_]{1,15}(?:-[A-Z0-9]{1,10})*|[A-Za-z]{2,}-[A-Za-z0-9_-]{2,22})\\b");
    private static final Pattern HEX_REG_PATTERN = Pattern.compile("\\b0[xX][0-9A-Fa-f]{2,4}\\b");
    private static final Pattern ZH_OPEN_TECH_PHRASE_PATTERN = Pattern.compile(
            "([\\u4e00-\\u9fa5]{1,5}(?:模式|机制|协议|算法|架构|缓存|索引|拦截器|过滤器链|过滤器|加载器|连接池|线程池|事务|切片|向量|图谱|网关|寄存器|传感器|功耗|重连|队列|集群|哨兵|持久化|序列化|分布式锁|互斥锁|代理|校验|缓冲区|帧格式|中断))");
    private static final Pattern ZH_LEADING_STOP_PATTERN = Pattern.compile(
            "^(?:的|了|和|与|在|是|把|将|对|从|中|等|及|或|个|种|该|本|各|其|为|配合|使用|通过|基于|采用|预防)+");
    private static final Set<String> UPPER_STOP_WORDS = Set.of(
            "GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH",
            "NULL", "TRUE", "FALSE", "THE", "AND", "FOR", "WITH", "FROM",
            "INTO", "THIS", "THAT", "UTF-8", "TODO", "NOTE", "INFO", "WARN", "ERROR");
    private static final Pattern TECH_ACRONYM_PATTERN = Pattern.compile(
            "\\b(Redis|Redisson|MySQL|Elasticsearch|Spring\\s*Boot|Spring\\s*Security|Spring\\s*AI|MyBatis-Plus|JWT|Docker|JVM|CORS|WAF|SSE|RRF|HNSW|BM25|OAuth2|Flyway|Jackson|OkHttp|RDB|AOF|HPA|Kubernetes|Rust|PyTorch|MQTT|CoAP|Modbus[-\\s]?RTU|Modbus[-\\s]?TCP|Modbus|RS[-\\s]?485|MAX485|LwM2M|WebSocket|TCP|UDP|HTTP|ESP32|STM32|FreeRTOS|LoRaWAN|LoRa|ZigBee|BLE|GATT|SHT3[015x]|I2C|SPI|UART|DMA|CRC[-\\s]?16|RingBuffer|Protobuf|gRPC|Kafka|Nginx)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Map<String, String> ENTITY_ALIASES = Map.ofEntries(
            Map.entry("modbus rtu", "modbus-rtu"),
            Map.entry("modbus tcp", "modbus-tcp"),
            Map.entry("rs485", "rs-485"),
            Map.entry("rs 485", "rs-485"),
            Map.entry("mqtt 5.0", "mqtt"),
            Map.entry("mqtt5", "mqtt"),
            Map.entry("mqtt 3.1.1", "mqtt"),
            Map.entry("crc16", "crc-16"),
            Map.entry("crc 16", "crc-16"),
            Map.entry("esp-32", "esp32"),
            Map.entry("keepalive", "keep-alive"),
            Map.entry("keep alive", "keep-alive"),
            Map.entry("环形缓冲区", "ringbuffer"),
            Map.entry("sht30", "sht3x"),
            Map.entry("sht31", "sht3x"),
            Map.entry("sht35", "sht3x"));
    private static final List<String> ZH_DOMAIN_TERMS = List.of(
            "分布式锁", "哨兵模式", "集群模式", "主从复制", "缓存击穿", "缓存穿透", "缓存雪崩",
            "持久化", "同源策略", "代理模式", "适配器模式", "竞态条件", "多数据源",
            "类加载器", "垃圾回收", "索引优化", "过滤器链", "向量检索", "混合检索", "重排序",
            "序列化", "反序列化", "逻辑过期", "互斥锁", "自动续期", "双写一致性", "读写分离",
            "边缘计算", "物联网", "传感器", "消息队列", "心跳机制", "断线重连", "重连风暴",
            "服务质量", "数据采集", "低功耗", "通信协议", "遗嘱消息", "会话接管", "退避重连",
            "保持寄存器", "输入寄存器", "半双工", "终端电阻", "滑动窗口", "环形缓冲区");
    private static final List<String> CAUSES_TRIGGERS = List.of("导致", "引发", "引起", "造成", "产生", "出现", "触发", "异常", "报错");
    private static final List<String> SOLVES_TRIGGERS = List.of("解决", "防护", "修复", "防止", "避免", "缓解", "消除", "治理");
    private static final List<String> IMPLEMENTS_TRIGGERS = List.of("基于", "实现", "采用", "通过", "借助", "依托");

    private final ObjectProvider<RagEntityEdgeMapper> edgeMapperProvider;
    private final ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider;
    private final ObjectProvider<RagEntityStatsMapper> statsMapperProvider;

    public KnowledgeGraphService(
            ObjectProvider<RagEntityEdgeMapper> edgeMapperProvider,
            ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider) {
        this(edgeMapperProvider, parentChunkMapperProvider, null);
    }

    @Autowired
    public KnowledgeGraphService(
            ObjectProvider<RagEntityEdgeMapper> edgeMapperProvider,
            ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider,
            ObjectProvider<RagEntityStatsMapper> statsMapperProvider) {
        this.edgeMapperProvider = edgeMapperProvider;
        this.parentChunkMapperProvider = parentChunkMapperProvider;
        this.statsMapperProvider = statsMapperProvider;
    }

    @Transactional(rollbackFor = Exception.class)
    public void indexDocumentGraph(Long userId, String sourceFilename, List<MarkdownSectionSplitter.ParentChunk> parents) {
        String inferredDocType = (parents != null && !parents.isEmpty()
                && parents.get(0).parentKey() != null
                && parents.get(0).parentKey().contains(":article:")) ? "article" : "upload";
        indexDocumentGraph(userId, sourceFilename, inferredDocType, parents);
    }

    @Transactional(rollbackFor = Exception.class)
    public void indexDocumentGraph(
            Long userId,
            String sourceFilename,
            String docType,
            List<MarkdownSectionSplitter.ParentChunk> parents) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || userId == null || sourceFilename == null || parents == null || parents.isEmpty()) {
            return;
        }
        String safeDocType = normalizeDocType(docType);
        deleteDocumentGraph(userId, sourceFilename, safeDocType);
        LocalDateTime now = LocalDateTime.now();
        List<RagEntityEdge> pendingEdges = new ArrayList<>();
        for (MarkdownSectionSplitter.ParentChunk parent : parents) {
            Map<String, RagEntityEdge> dedupEdges = extractParentEdges(
                    userId, sourceFilename, safeDocType, parent.parentKey(), parent.content(), now);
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
        refreshEntityStatsForScope(userId, safeDocType);
    }

    public void deleteDocumentGraph(Long userId, String sourceFilename) {
        deleteDocumentGraph(userId, sourceFilename, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteDocumentGraph(Long userId, String sourceFilename, String docType) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || userId == null || sourceFilename == null || sourceFilename.isBlank()) {
            return;
        }
        LambdaQueryWrapper<RagEntityEdge> wrapper = new LambdaQueryWrapper<RagEntityEdge>()
                .eq(RagEntityEdge::getUserId, userId)
                .eq(RagEntityEdge::getSourceFilename, sourceFilename);
        if (docType != null && !docType.isBlank()) {
            wrapper.eq(RagEntityEdge::getDocType, normalizeDocType(docType));
        }
        edgeMapper.delete(wrapper);
        if (docType != null && !docType.isBlank()) {
            refreshEntityStatsForScope(userId, normalizeDocType(docType));
        }
    }

    /**
     * 在实体-父块异构二分图上执行个性化 PageRank（α=0.25, β=0.5, ε=1e-5, Tmax=20），
     * 返回按 PPR 稳态得分降序排列的 parent_key -> pprScore，直接参与 Parent-Level RRF 融合。
     */
    public LinkedHashMap<String, Double> expandMultiHopParentScores(
            Long userId, String query, String fileName, int limit, boolean includeCommunity) {
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        if (edgeMapper == null || userId == null || query == null || query.isBlank()) {
            return new LinkedHashMap<>();
        }
        List<String> seeds = extractEntities(query);
        if (seeds.isEmpty()) {
            return new LinkedHashMap<>();
        }

        List<RagEntityEdge> hop1 = queryEdges(edgeMapper, userId, seeds, fileName, 80, includeCommunity);
        if (hop1.isEmpty()) {
            return new LinkedHashMap<>();
        }

        Set<String> allEdgesSeen = new LinkedHashSet<>();
        List<RagEntityEdge> subgraph = new ArrayList<>();
        Set<String> hop2SeedSet = new LinkedHashSet<>();
        Set<String> seedSet = new HashSet<>(seeds);
        for (RagEntityEdge edge : hop1) {
            if (addUniqueEdge(allEdgesSeen, subgraph, edge)) {
                if (edge.getSourceEntity() != null && !seedSet.contains(edge.getSourceEntity())) {
                    hop2SeedSet.add(edge.getSourceEntity());
                }
                if (edge.getTargetEntity() != null && !seedSet.contains(edge.getTargetEntity())) {
                    hop2SeedSet.add(edge.getTargetEntity());
                }
            }
        }

        Map<String, Double> initialIdf = loadEntityIdfMap(userId, subgraph, includeCommunity);
        Map<String, Double> globalIdf = initialIdf;
        if (!hop2SeedSet.isEmpty()) {
            List<String> topHop2Seeds = hop2SeedSet.stream()
                    .sorted((a, b) -> Double.compare(
                            initialIdf.getOrDefault(b, 0.5),
                            initialIdf.getOrDefault(a, 0.5)))
                    .limit(8)
                    .toList();
            List<RagEntityEdge> hop2 = queryEdges(edgeMapper, userId, topHop2Seeds, fileName, 80, includeCommunity);
            for (RagEntityEdge edge : hop2) {
                addUniqueEdge(allEdgesSeen, subgraph, edge);
            }
            globalIdf = loadEntityIdfMap(userId, subgraph, includeCommunity);
        }

        Map<String, Double> parentScores = runBipartitePpr(seeds, subgraph, globalIdf);
        LinkedHashMap<String, Double> ranked = new LinkedHashMap<>();
        parentScores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(Math.max(1, limit))
                .forEach(e -> ranked.put(e.getKey(), e.getValue()));
        return ranked;
    }

    Map<String, Double> runBipartitePpr(
            List<String> seeds,
            List<RagEntityEdge> edges,
            Map<String, Double> entityIdf) {
        if (seeds == null || seeds.isEmpty() || edges == null || edges.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Double>> entityToEntity = new HashMap<>();
        Map<String, Map<String, Double>> entityToParent = new HashMap<>();
        Map<String, Map<String, Double>> parentToEntity = new HashMap<>();

        for (RagEntityEdge edge : edges) {
            String src = edge.getSourceEntity();
            String dst = edge.getTargetEntity();
            String pk = edge.getParentKey();
            double w = edge.getWeight() != null && edge.getWeight() > 0 ? edge.getWeight() : 1.0;
            if (src != null && dst != null && !src.equals(dst)) {
                entityToEntity.computeIfAbsent(src, k -> new HashMap<>()).merge(dst, w, Double::sum);
                entityToEntity.computeIfAbsent(dst, k -> new HashMap<>()).merge(src, w, Double::sum);
            }
            if (pk != null && !pk.isBlank()) {
                if (src != null) {
                    entityToParent.computeIfAbsent(src, k -> new HashMap<>()).merge(pk, w, Double::sum);
                    parentToEntity.computeIfAbsent(pk, k -> new HashMap<>()).merge(src, w, Double::sum);
                }
                if (dst != null) {
                    entityToParent.computeIfAbsent(dst, k -> new HashMap<>()).merge(pk, w, Double::sum);
                    parentToEntity.computeIfAbsent(pk, k -> new HashMap<>()).merge(dst, w, Double::sum);
                }
            }
        }

        Map<String, Double> seedDist = new HashMap<>();
        double seedSum = 0.0;
        for (String s : seeds) {
            if (entityToEntity.containsKey(s) || entityToParent.containsKey(s)) {
                double idf = entityIdf.getOrDefault(s, 0.5);
                seedDist.put(s, idf);
                seedSum += idf;
            }
        }
        if (seedSum == 0.0) {
            return Map.of();
        }
        for (Map.Entry<String, Double> e : seedDist.entrySet()) {
            e.setValue(e.getValue() / seedSum);
        }

        Map<String, Double> entRank = new HashMap<>(seedDist);
        Map<String, Double> parRank = new HashMap<>();

        for (int iter = 0; iter < PPR_MAX_ITER; iter++) {
            Map<String, Double> nextEnt = new HashMap<>();
            Map<String, Double> nextPar = new HashMap<>();

            for (Map.Entry<String, Double> sd : seedDist.entrySet()) {
                nextEnt.merge(sd.getKey(), PPR_ALPHA * sd.getValue(), Double::sum);
            }

            double stayProb = 1.0 - PPR_ALPHA;
            for (Map.Entry<String, Double> e : entRank.entrySet()) {
                String u = e.getKey();
                double mass = stayProb * e.getValue();
                if (mass <= 0.0) {
                    continue;
                }
                Map<String, Double> nbrParents = entityToParent.getOrDefault(u, Map.of());
                Map<String, Double> nbrEnts = entityToEntity.getOrDefault(u, Map.of());
                double parFrac = nbrEnts.isEmpty() ? 1.0 : (nbrParents.isEmpty() ? 0.0 : PPR_BETA);
                double entFrac = 1.0 - parFrac;

                if (!nbrParents.isEmpty() && parFrac > 0.0) {
                    double totalW = nbrParents.values().stream().mapToDouble(Double::doubleValue).sum();
                    if (totalW > 0.0) {
                        for (Map.Entry<String, Double> pe : nbrParents.entrySet()) {
                            nextPar.merge(pe.getKey(), mass * parFrac * (pe.getValue() / totalW), Double::sum);
                        }
                    }
                }
                if (!nbrEnts.isEmpty() && entFrac > 0.0) {
                    double totalW = nbrEnts.values().stream().mapToDouble(Double::doubleValue).sum();
                    if (totalW > 0.0) {
                        for (Map.Entry<String, Double> ee : nbrEnts.entrySet()) {
                            nextEnt.merge(ee.getKey(), mass * entFrac * (ee.getValue() / totalW), Double::sum);
                        }
                    }
                }
            }

            for (Map.Entry<String, Double> p : parRank.entrySet()) {
                String pk = p.getKey();
                double mass = stayProb * p.getValue();
                if (mass <= 0.0) {
                    continue;
                }
                Map<String, Double> nbrEnts = parentToEntity.getOrDefault(pk, Map.of());
                double totalW = nbrEnts.values().stream().mapToDouble(Double::doubleValue).sum();
                if (totalW > 0.0) {
                    for (Map.Entry<String, Double> ee : nbrEnts.entrySet()) {
                        nextEnt.merge(ee.getKey(), mass * (ee.getValue() / totalW), Double::sum);
                    }
                }
            }

            double delta = computeL1Diff(entRank, nextEnt) + computeL1Diff(parRank, nextPar);
            entRank = nextEnt;
            parRank = nextPar;
            if (delta < PPR_EPSILON) {
                break;
            }
        }
        return parRank;
    }

    private double computeL1Diff(Map<String, Double> a, Map<String, Double> b) {
        double diff = 0.0;
        Set<String> keys = new HashSet<>(a.keySet());
        keys.addAll(b.keySet());
        for (String k : keys) {
            diff += Math.abs(a.getOrDefault(k, 0.0) - b.getOrDefault(k, 0.0));
        }
        return diff;
    }

    public List<Document> expandMultiHopContext(Long userId, String query, String fileName, int limit) {
        return expandMultiHopContext(userId, query, fileName, limit, false);
    }

    public List<Document> expandMultiHopContext(
            Long userId, String query, String fileName, int limit, boolean includeCommunity) {
        RagParentChunkMapper parentMapper = parentChunkMapperProvider != null ? parentChunkMapperProvider.getIfAvailable() : null;
        if (parentMapper == null) {
            return List.of();
        }
        LinkedHashMap<String, Double> scores = expandMultiHopParentScores(userId, query, fileName, limit, includeCommunity);
        if (scores.isEmpty()) {
            return List.of();
        }

        List<String> rankedKeys = new ArrayList<>(scores.keySet());
        List<RagParentChunk> chunks = parentMapper.selectList(
                new LambdaQueryWrapper<RagParentChunk>().in(RagParentChunk::getParentKey, rankedKeys));
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        Map<String, RagParentChunk> byKey = new HashMap<>();
        for (RagParentChunk c : chunks) {
            byKey.put(c.getParentKey(), c);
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
                    .score(scores.getOrDefault(key, 0.0))
                    .build());
        }
        return docs;
    }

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

        Map<String, String> docTypesBySource = new HashMap<>();
        Map<String, List<MarkdownSectionSplitter.ParentChunk>> bySource = new LinkedHashMap<>();
        for (RagParentChunk row : chunks) {
            if (row.getSourceFilename() == null || row.getContent() == null) {
                continue;
            }
            docTypesBySource.putIfAbsent(row.getSourceFilename(), normalizeDocType(row.getDocType()));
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
        Set<String> affectedDocTypes = new HashSet<>();
        for (Map.Entry<String, List<MarkdownSectionSplitter.ParentChunk>> entry : bySource.entrySet()) {
            String sourceName = entry.getKey();
            String docType = docTypesBySource.getOrDefault(sourceName, "upload");
            affectedDocTypes.add(docType);
            for (MarkdownSectionSplitter.ParentChunk parent : entry.getValue()) {
                Map<String, RagEntityEdge> dedupEdges = extractParentEdges(
                        userId, sourceName, docType, parent.parentKey(), parent.content(), now);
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
        for (String dt : affectedDocTypes) {
            refreshEntityStatsForScope(userId, dt);
        }

        return Map.of(
                "documentsReindexed", bySource.size(),
                "totalEdges", allEdges.size());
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
                e.put("docType", r.getDocType());
                e.put("parentKey", r.getParentKey());
                e.put("weight", r.getWeight());
                edges.add(e);
            }
        }

        List<Map<String, Object>> nodes = nodeDegree.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(50)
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
            entities.add(normalizeEntity(annoMatcher.group()));
        }
        Matcher camelMatcher = CAMEL_IDENT_PATTERN.matcher(text);
        while (camelMatcher.find()) {
            entities.add(normalizeEntity(camelMatcher.group()));
        }
        Matcher techMatcher = TECH_ACRONYM_PATTERN.matcher(text);
        while (techMatcher.find()) {
            entities.add(normalizeEntity(techMatcher.group()));
        }
        Matcher hexMatcher = HEX_REG_PATTERN.matcher(text);
        while (hexMatcher.find()) {
            entities.add(normalizeEntity(hexMatcher.group()));
        }
        Matcher codeMatcher = BACKTICK_CODE_PATTERN.matcher(text);
        while (codeMatcher.find()) {
            String sym = codeMatcher.group(1).trim();
            if (!sym.contains(" ") && !sym.matches("^[\\d._-]+$")) {
                entities.add(normalizeEntity(sym));
            }
        }
        Matcher upperMatcher = UPPER_OR_HYPHEN_TECH_PATTERN.matcher(text);
        while (upperMatcher.find()) {
            String token = upperMatcher.group().trim();
            String upper = token.toUpperCase(Locale.ROOT);
            if (!UPPER_STOP_WORDS.contains(upper) && !token.matches("^[0-9-]+$")) {
                entities.add(normalizeEntity(token));
            }
        }
        for (String term : ZH_DOMAIN_TERMS) {
            if (text.contains(term)) {
                entities.add(normalizeEntity(term));
            }
        }
        Matcher zhOpenMatcher = ZH_OPEN_TECH_PHRASE_PATTERN.matcher(text);
        while (zhOpenMatcher.find()) {
            String cleaned = ZH_LEADING_STOP_PATTERN.matcher(zhOpenMatcher.group(1)).replaceFirst("");
            if (cleaned.length() >= 3 && cleaned.length() <= 8) {
                entities.add(normalizeEntity(cleaned));
            }
        }

        return new ArrayList<>(entities);
    }

    String normalizeEntity(String raw) {
        if (raw == null) {
            return "";
        }
        String norm = raw.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        return ENTITY_ALIASES.getOrDefault(norm, norm);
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

    private void refreshEntityStatsForScope(Long userId, String docType) {
        RagEntityStatsMapper statsMapper = statsMapperProvider != null ? statsMapperProvider.getIfAvailable() : null;
        RagEntityEdgeMapper edgeMapper = edgeMapperProvider != null ? edgeMapperProvider.getIfAvailable() : null;
        if (statsMapper == null || edgeMapper == null || userId == null) {
            return;
        }
        String safeDocType = normalizeDocType(docType);
        List<RagEntityEdge> allEdges = edgeMapper.selectList(
                new LambdaQueryWrapper<RagEntityEdge>()
                        .eq(RagEntityEdge::getUserId, userId)
                        .eq(RagEntityEdge::getDocType, safeDocType));
        statsMapper.delete(new LambdaQueryWrapper<RagEntityStats>()
                .eq(RagEntityStats::getUserId, userId)
                .eq(RagEntityStats::getDocType, safeDocType));
        if (allEdges == null || allEdges.isEmpty()) {
            return;
        }
        Set<String> allDocs = new HashSet<>();
        Map<String, Set<String>> entityDocs = new HashMap<>();
        for (RagEntityEdge edge : allEdges) {
            String doc = edge.getSourceFilename();
            if (doc == null) {
                continue;
            }
            allDocs.add(doc);
            if (edge.getSourceEntity() != null) {
                entityDocs.computeIfAbsent(edge.getSourceEntity(), k -> new HashSet<>()).add(doc);
            }
            if (edge.getTargetEntity() != null) {
                entityDocs.computeIfAbsent(edge.getTargetEntity(), k -> new HashSet<>()).add(doc);
            }
        }
        int totalDocs = Math.max(1, allDocs.size());
        LocalDateTime now = LocalDateTime.now();
        List<RagEntityStats> batch = new ArrayList<>(entityDocs.size());
        for (Map.Entry<String, Set<String>> entry : entityDocs.entrySet()) {
            RagEntityStats stat = new RagEntityStats();
            stat.setUserId(userId);
            stat.setDocType(safeDocType);
            stat.setEntity(entry.getKey());
            stat.setDocFreq(entry.getValue().size());
            stat.setTotalDocs(totalDocs);
            stat.setGmtModified(now);
            batch.add(stat);
        }
        for (int start = 0; start < batch.size(); start += EDGE_INSERT_BATCH_SIZE) {
            int end = Math.min(batch.size(), start + EDGE_INSERT_BATCH_SIZE);
            statsMapper.upsertBatch(batch.subList(start, end));
        }
    }

    private Map<String, Double> loadEntityIdfMap(Long userId, List<RagEntityEdge> subgraph, boolean includeCommunity) {
        Map<String, Set<String>> localDf = new HashMap<>();
        Set<String> allEntities = new HashSet<>();
        Set<String> localDocs = new HashSet<>();
        for (RagEntityEdge edge : subgraph) {
            if (edge.getSourceFilename() != null) {
                localDocs.add(edge.getSourceFilename());
            }
            if (edge.getSourceEntity() != null) {
                allEntities.add(edge.getSourceEntity());
                if (edge.getSourceFilename() != null) {
                    localDf.computeIfAbsent(edge.getSourceEntity(), k -> new HashSet<>()).add(edge.getSourceFilename());
                }
            }
            if (edge.getTargetEntity() != null) {
                allEntities.add(edge.getTargetEntity());
                if (edge.getSourceFilename() != null) {
                    localDf.computeIfAbsent(edge.getTargetEntity(), k -> new HashSet<>()).add(edge.getSourceFilename());
                }
            }
        }

        Map<String, Double> idf = new HashMap<>();
        RagEntityStatsMapper statsMapper = statsMapperProvider != null ? statsMapperProvider.getIfAvailable() : null;
        if (statsMapper != null && !allEntities.isEmpty()) {
            List<RagEntityStats> statsRows = statsMapper.selectByEntities(
                    userId, new ArrayList<>(allEntities), includeCommunity);
            if (statsRows != null) {
                Map<String, Integer> aggDf = new HashMap<>();
                int maxTotalDocs = 1;
                for (RagEntityStats row : statsRows) {
                    aggDf.merge(row.getEntity(), row.getDocFreq() != null ? row.getDocFreq() : 1, Integer::sum);
                    if (row.getTotalDocs() != null && row.getTotalDocs() > maxTotalDocs) {
                        maxTotalDocs = row.getTotalDocs();
                    }
                }
                for (Map.Entry<String, Integer> e : aggDf.entrySet()) {
                    idf.put(e.getKey(), Math.log1p((double) maxTotalDocs / (1.0 + e.getValue())) + 0.1);
                }
            }
        }

        int fallbackTotal = Math.max(1, localDocs.size());
        for (String entity : allEntities) {
            idf.computeIfAbsent(entity, k -> {
                int df = localDf.getOrDefault(k, Set.of()).size();
                return 1.0 / (1.0 + Math.log1p(Math.max(0, df - 1))) + 0.05 * Math.min(1.0, fallbackTotal / 10.0);
            });
        }
        return idf;
    }

    private List<RagEntityEdge> queryEdges(
            RagEntityEdgeMapper mapper,
            Long userId,
            List<String> entities,
            String fileName,
            int limit,
            boolean includeCommunity) {
        List<RagEntityEdge> indexed = mapper.selectByEntitiesIndexed(userId, entities, fileName, limit, includeCommunity);
        return indexed != null ? indexed : List.of();
    }

    private boolean addUniqueEdge(Set<String> seen, List<RagEntityEdge> target, RagEntityEdge edge) {
        String key = edge.getSourceEntity() + "|" + edge.getRelation() + "|" + edge.getTargetEntity()
                + "|" + edge.getParentKey();
        if (seen.add(key)) {
            target.add(edge);
            return true;
        }
        return false;
    }

    private Map<String, RagEntityEdge> extractParentEdges(
            Long userId,
            String sourceFilename,
            String docType,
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
                            dedupEdges, userId, sourceFilename, docType, parentKey,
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
                            dedupEdges, userId, sourceFilename, docType, parentKey,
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
            String docType,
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
        edge.setDocType(docType);
        edge.setParentKey(parentKey);
        edge.setWeight(weight);
        edge.setGmtCreate(now);
        dedupEdges.put(key, edge);
    }

    private String normalizeDocType(String docType) {
        return "article".equalsIgnoreCase(docType) ? "article" : "upload";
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
}

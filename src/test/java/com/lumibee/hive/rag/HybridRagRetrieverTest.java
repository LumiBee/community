package com.lumibee.hive.rag;

import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.RagParentChunk;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HybridRagRetrieverTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    void rrfFusionPromotesDocumentWithBothVectorAndLexicalSignals() {
        HybridRagRetriever retriever = new HybridRagRetriever(providerOf(null));

        Document docWeakLexical = new Document("doc-1", "这是一段关于通用系统架构设计的泛泛介绍。", Map.of("source_filename", "a.pdf"));
        Document docStrongBoth = new Document("doc-2", "Redis 缓存击穿防护采用互斥锁与逻辑过期策略，降低高并发数据库压力。", Map.of("source_filename", "redis.pdf", "page_number", 3));
        Document docOnlyVector = new Document("doc-3", "分布式存储系统的可用性与一致性权衡。", Map.of("source_filename", "b.pdf"));

        Map<String, Document> candidates = new LinkedHashMap<>();
        candidates.put("doc-1", docWeakLexical);
        candidates.put("doc-2", docStrongBoth);
        candidates.put("doc-3", docOnlyVector);

        // 假设向量检索初始把 doc-1 排第 1，doc-2 排第 2；但词法匹配与第二路均命中 doc-2
        Map<String, Integer> primaryRank = Map.of("doc-1", 1, "doc-2", 2, "doc-3", 3);
        Map<String, Integer> secondaryRank = Map.of("doc-2", 1, "doc-3", 2);

        List<Document> fused = retriever.fuseWithRrf(
                candidates,
                primaryRank,
                secondaryRank,
                "Redis 缓存击穿 互斥锁",
                2);

        assertEquals(2, fused.size());
        assertEquals("doc-2", fused.get(0).getId());
    }

    @Test
    void rrfFusionPromotesEsBm25ExclusiveHitIntoTopResults() {
        HybridRagRetriever retriever = new HybridRagRetriever(providerOf(null));

        Document vectorOnly = new Document("v1", "系统日志监控平台搭建经验分享。", Map.of("source_filename", "ops.md"));
        Document bm25Exact = new Document("b1", "排查 ERR_OOM_DIRECT_BUF_4096 内存溢出需要调整 MaxDirectMemorySize。", Map.of("source_filename", "jvm.md", "section_title", "JVM > 堆外内存"));

        Map<String, Document> candidates = new LinkedHashMap<>();
        candidates.put("v1", vectorOnly);
        candidates.put("b1", bm25Exact);

        List<Document> fused = retriever.fuseWithRrf(
                candidates,
                Map.of("v1", 1),
                Map.of(),
                Map.of("b1", 1),
                "ERR_OOM_DIRECT_BUF_4096 MaxDirectMemorySize",
                2);

        assertEquals(2, fused.size());
        assertEquals("b1", fused.get(0).getId());
    }

    @Test
    void advancedRetrieveDeduplicatesAndBuildsCitationsWithFallbackWhenRewriterFails() {
        QueryRewriter failingRewriter = mock(QueryRewriter.class);
        when(failingRewriter.rewriteQuery(any())).thenThrow(new RuntimeException("LLM timeout"));

        HybridRagRetriever retriever = new HybridRagRetriever(providerOf(failingRewriter));
        VectorStore vectorStore = mock(VectorStore.class);

        Document d1 = new Document("c1", "Spring AI 支持通过 VectorStore 对接 Elasticsearch 向量检索。",
                Map.of("source_filename", "spring-ai.pdf", "doc_type", "pdf", "page_number", 12));
        Document d2 = new Document("c2", "RRF 倒数排名融合可以有效结合语义检索与词法匹配。",
                Map.of("source_filename", "RAG实战", "doc_type", "article", "article_id", 42));

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(d1, d2));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "RRF 倒数排名融合", 1L, null, true, 5);

        assertEquals("advanced", result.getMode());
        assertEquals("RRF 倒数排名融合", result.getRewrittenQuery());
        assertEquals(2, result.getDocuments().size());
        assertEquals(2, result.getCitations().size());
        assertEquals("RAG实战", result.getCitations().get(0).getSourceName());
        assertEquals("article", result.getCitations().get(0).getDocType());
        assertEquals(42, result.getCitations().get(0).getArticleId());
    }

    @Test
    void naiveModeSkipsRewriterAndReturnsDirectVectorResults() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        HybridRagRetriever retriever = new HybridRagRetriever(providerOf(rewriter));
        VectorStore vectorStore = mock(VectorStore.class);

        Document d1 = new Document("n1", "JVM 垃圾回收采用分代收集思想。", Map.of("source_filename", "jvm.pdf"));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(d1));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "JVM 垃圾回收", 1L, "jvm.pdf", false, 5);

        assertEquals("naive", result.getMode());
        assertEquals(1, result.getCitations().size());
        assertEquals("jvm.pdf", result.getCitations().get(0).getSourceName());
    }

    @Test
    void extractTermsSupportsChineseBigramsAndEnglishTokens() {
        HybridRagRetriever retriever = new HybridRagRetriever(providerOf(null));
        Set<String> terms = retriever.extractTerms("Spring Boot 缓存击穿");
        assertTrue(terms.contains("spring"));
        assertTrue(terms.contains("boot"));
        assertTrue(terms.contains("缓存"));
        assertTrue(terms.contains("击穿"));
        assertFalse(terms.isEmpty());
    }

    @Test
    void hybridModeSkipsQueryRewriterEvenWhenAvailable() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.rewriteQuery(any())).thenThrow(new AssertionError("hybrid mode should not invoke rewriter"));

        HybridRagRetriever retriever = new HybridRagRetriever(providerOf(rewriter));
        VectorStore vectorStore = mock(VectorStore.class);
        Document d1 = new Document("h1", "Elasticsearch BM25 倒排索引与 HNSW 向量融合。", Map.of("source_filename", "es.md", "section_title", "ES > 混合检索"));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(d1));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "BM25 HNSW", 1L, null, "hybrid", 5);

        assertEquals("hybrid", result.getMode());
        assertEquals("BM25 HNSW", result.getRewrittenQuery());
        assertEquals(1, result.getCitations().size());
        assertEquals("ES > 混合检索", result.getCitations().get(0).getSectionTitle());
    }

    @Test
    void bm25RelevanceGateRejectsOutOfDomainHanziCharNoise() {
        HybridRagRetriever retriever = new HybridRagRetriever(providerOf(null));
        String dockerText = "[文档: Docker 入门指南.md]\n容器技术解决了如何自动化部署与环境隔离的问题。";
        String oodQuery = "Kubernetes HPA 如何依据 GPU 利用率自定义指标进行 Pod 自动扩缩容？";
        String inDomainQuery = "Docker 容器技术如何解决环境依赖隔离问题？";

        assertFalse(retriever.passesBm25RelevanceGate(dockerText, oodQuery));
        assertTrue(retriever.passesBm25RelevanceGate(dockerText, inDomainQuery));
    }

    @Test
    void rerankModeReordersAndFiltersLowConfidenceOodHits() {
        DashScopeRerankClient reranker = mock(DashScopeRerankClient.class);
        when(reranker.isAvailable()).thenReturn(true);

        Document lowDoc = new Document("ood-1", "Kubernetes Pod 日志采集说明", Map.of("source_filename", "es.md"));
        when(reranker.rerank(any(), any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.eq(true)))
                .thenReturn(new DashScopeRerankClient.RerankOutcome(true, List.of(), Map.of("ood-1", 0.09)));

        HybridRagRetriever retriever = new HybridRagRetriever(
                providerOf((QueryRewriter) null),
                providerOf(reranker),
                "knowledge_base_vector_idx");

        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(lowDoc));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "Kubernetes HPA GPU 扩缩容", 1L, null, "rerank", List.of(), 5);

        assertTrue(result.isRerankApplied());
        assertTrue(result.getDocuments().isEmpty());
        assertTrue(result.getCitations().isEmpty());
    }

    @Test
    void exactTermRouteSkipsRewriterAndHydratesParentChunksWithMmrDeduplication() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);

        RagParentChunk parent = new RagParentChunk();
        parent.setParentKey("u1:md:p0");
        parent.setContent("[文档: jvm.md > 类加载器]\n完整的 RestartClassLoader 导致的 ClassCastException 排查与 spring-devtools.properties 解决方案全文。");
        when(parentMapper.selectList(any())).thenReturn(List.of(parent));

        HybridRagRetriever retriever = new HybridRagRetriever(
                providerOf(rewriter),
                providerOf((DashScopeRerankClient) null),
                "hivelumi_knowledge",
                providerOf(new QueryRouter()),
                providerOf(parentMapper),
                providerOf((RagRetrievalCacheService) null));

        Document child1 = new Document("c1", "RestartClassLoader 导致 ClassCastException 异常片段1",
                Map.of("source_filename", "jvm.md", "parent_key", "u1:md:p0"));
        Document child2 = new Document("c2", "RestartClassLoader 导致 ClassCastException 异常片段2",
                Map.of("source_filename", "jvm.md", "parent_key", "u1:md:p0"));
        Document distinctDoc = new Document("c3", "JVM 双亲委派模型打破场景与线程上下文类加载器详解。",
                Map.of("source_filename", "classloader.md"));

        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(child1, child2, distinctDoc));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "RestartClassLoader ClassCastException", 1L, null, "advanced", List.of(), 3);

        verify(rewriter, never()).rewriteQuery(any());
        verify(rewriter, never()).rewriteQueryWithHistory(any(), any());
        assertEquals("EXACT_TERM", result.getRouteType());
        assertEquals(1, result.getParentExpandedCount());
        // child1 与 child2 共享同一个 parent_key，回溯后应自动去重合并
        assertEquals(2, result.getDocuments().size());
        assertTrue(result.getDocuments().get(0).getText().contains("spring-devtools.properties 解决方案全文"));
        assertTrue(result.getCitations().get(0).getSnippet().contains("异常片段"));
    }

    @Test
    void globalSummaryRouteFetchesOrderedParentChunksWithoutVectorSearch() {
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);
        RagParentChunk p0 = new RagParentChunk();
        p0.setParentKey("u1:pdf:p0");
        p0.setUserId(1L);
        p0.setDocType("pdf");
        p0.setSourceFilename("arch.pdf");
        p0.setPageNumber(1);
        p0.setChunkOrder(0);
        p0.setContent("第一章：系统总体架构与技术选型。");

        RagParentChunk p1 = new RagParentChunk();
        p1.setParentKey("u1:pdf:p1");
        p1.setUserId(1L);
        p1.setDocType("pdf");
        p1.setSourceFilename("arch.pdf");
        p1.setPageNumber(8);
        p1.setChunkOrder(1);
        p1.setContent("第八章：压测结果与性能优化结论。");

        when(parentMapper.selectList(any())).thenReturn(List.of(p0, p1));

        HybridRagRetriever retriever = new HybridRagRetriever(
                providerOf((QueryRewriter) null),
                providerOf((DashScopeRerankClient) null),
                "hivelumi_knowledge",
                providerOf(new QueryRouter()),
                providerOf(parentMapper),
                providerOf((RagRetrievalCacheService) null));

        VectorStore vectorStore = mock(VectorStore.class);
        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "请总结这篇文档的核心内容", 1L, "arch.pdf", "advanced", List.of(), 5);

        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
        assertEquals("GLOBAL_SUMMARY", result.getRouteType());
        assertEquals(2, result.getDocuments().size());
        assertEquals(2, result.getParentExpandedCount());
    }

    @Test
    void bypassCacheSkipsReadAndWriteWhileDeduplicatingVectorCount() {
        RagRetrievalCacheService cacheService = mock(RagRetrievalCacheService.class);
        HybridRagRetriever retriever = new HybridRagRetriever(
                providerOf((QueryRewriter) null),
                providerOf((DashScopeRerankClient) null),
                "hivelumi_knowledge",
                providerOf(new QueryRouter()),
                providerOf((RagParentChunkMapper) null),
                providerOf(cacheService));

        Document d1 = new Document("d1", "Spring Boot 自动装配与条件注解机制详解。", Map.of("source_filename", "boot.md"));
        Document d2 = new Document("d2", "Elasticsearch 倒排索引与向量混合检索实践。", Map.of("source_filename", "es.md"));
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(d1, d2));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "Spring Boot 自动装配机制如何实现", 1L, null, "hybrid", List.of(), 5, true);

        verify(cacheService, never()).get(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong());
        verify(cacheService, never()).put(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any());
        assertEquals(2, result.getVectorCandidateCount());
    }

    @Test
    void advancedNoGraphSkipsKnowledgeGraphExpansion() {
        KnowledgeGraphService graphService = mock(KnowledgeGraphService.class);
        HybridRagRetriever retriever = new HybridRagRetriever(
                providerOf((QueryRewriter) null),
                providerOf((DashScopeRerankClient) null),
                "hivelumi_knowledge",
                providerOf(new QueryRouter()),
                providerOf((RagParentChunkMapper) null),
                providerOf((RagRetrievalCacheService) null),
                providerOf(graphService),
                providerOf((RagObservabilityService) null));

        Document d1 = new Document("d1", "MQTT 心跳保活与断线重连参数说明。", Map.of("source_filename", "iot.md"));
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(d1));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "MQTT 心跳保活", 1L, null, "advanced_no_graph", List.of(), 5, true);

        assertEquals("advanced_no_graph", result.getMode());
        verify(graphService, never()).expandMultiHopContext(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());
        verify(graphService, never()).expandMultiHopContext(
                any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void multiHopDecomposesSubQueriesAndPrioritizesMmrWithRealScores() {
        QueryRewriter rewriter = mock(QueryRewriter.class);
        HybridRagRetriever retriever = new HybridRagRetriever(
                providerOf(rewriter),
                providerOf((DashScopeRerankClient) null),
                "hivelumi_knowledge",
                providerOf(new QueryRouter()),
                providerOf((RagParentChunkMapper) null),
                providerOf((RagRetrievalCacheService) null));

        Document corsDoc = new Document("c-cors", "CORS 同源策略与跨域请求头配置详解。", Map.of("source_filename", "CORS.md"));
        Document jwtDoc = new Document("c-jwt", "JWT 无状态认证与 Spring Security 过滤器链鉴权。", Map.of("source_filename", "JWT.md"));

        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(corsDoc, jwtDoc));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore,
                "结合前后端分离的 CORS 约束与 JWT 无状态认证机制，请求在 Spring Security 过滤器链中是如何被鉴权放行的？",
                1L, null, "advanced_no_graph", List.of(), 5, true, true);

        assertEquals("MULTI_HOP", result.getRouteType());
        verify(rewriter, never()).rewriteQuery(any());
        verify(rewriter, never()).rewriteQueryWithHistory(any(), any());
        assertEquals(2, result.getDocuments().size());
    }

    @Test
    void nullUserIdFailsClosedWhenNotCommunityScoped() {
        HybridRagRetriever retriever = new HybridRagRetriever(providerOf((QueryRewriter) null));
        VectorStore vectorStore = mock(VectorStore.class);

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "MQTT 心跳", null, null, "advanced", List.of(), 5, true, false);

        assertEquals("DENIED_NO_USER", result.getRouteType());
        assertTrue(result.getDocuments().isEmpty());
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void parentHydrationIsolatesNeighborLookupByUserAndDocType() {
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);
        RagParentChunk pUser1 = new RagParentChunk();
        pUser1.setParentKey("u1:md:p1");
        pUser1.setUserId(1L);
        pUser1.setDocType("upload");
        pUser1.setSourceFilename("shared.md");
        pUser1.setChunkOrder(1);
        pUser1.setContent("租户1内容。");

        RagParentChunk pUser1Neighbor = new RagParentChunk();
        pUser1Neighbor.setParentKey("u1:md:p0");
        pUser1Neighbor.setUserId(1L);
        pUser1Neighbor.setDocType("upload");
        pUser1Neighbor.setSourceFilename("shared.md");
        pUser1Neighbor.setChunkOrder(0);
        pUser1Neighbor.setContent("租户1前置章节。");

        RagParentChunk pUser2 = new RagParentChunk();
        pUser2.setParentKey("u2:md:p1");
        pUser2.setUserId(2L);
        pUser2.setDocType("upload");
        pUser2.setSourceFilename("shared.md");
        pUser2.setChunkOrder(1);
        pUser2.setContent("租户2机密内容。");

        when(parentMapper.selectList(any())).thenReturn(
                List.of(pUser1, pUser2),
                List.of(pUser1Neighbor, pUser1),
                List.of(pUser2));

        HybridRagRetriever retriever = new HybridRagRetriever(
                providerOf((QueryRewriter) null),
                providerOf((DashScopeRerankClient) null),
                "hivelumi_knowledge",
                providerOf(new QueryRouter()),
                providerOf(parentMapper),
                providerOf((RagRetrievalCacheService) null));

        Document c1 = new Document("c1", "租户1片段", Map.of("source_filename", "shared.md", "parent_key", "u1:md:p1"));
        Document c2 = new Document("c2", "租户2片段", Map.of("source_filename", "shared.md", "parent_key", "u2:md:p1"));
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(c1, c2));

        HybridRagRetriever.RetrievalResult result = retriever.retrieve(
                vectorStore, "shared 章节", 1L, null, "hybrid", List.of(), 5, true, true);

        assertEquals(2, result.getDocuments().size());
        verify(parentMapper, org.mockito.Mockito.times(3)).selectList(any());
        assertTrue(result.getDocuments().stream()
                .filter(d -> "c2".equals(d.getId()))
                .noneMatch(d -> d.getText().contains("租户1前置章节")));
    }
}

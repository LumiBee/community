package com.lumibee.hive.rag;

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
import static org.mockito.Mockito.when;

class HybridRagRetrieverTest {

    @SuppressWarnings("unchecked")
    private ObjectProvider<QueryRewriter> providerOf(QueryRewriter rewriter) {
        ObjectProvider<QueryRewriter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(rewriter);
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
}

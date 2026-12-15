package com.lumibee.hive.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.rag.HybridRagRetriever;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagEvaluationServiceTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    void loadsExpanded44CaseDatasetWithIotMultiHopAndNegativeTrap() {
        RagEvaluationService service = new RagEvaluationService(
                providerOf(null), new HybridRagRetriever(providerOf(null)),
                providerOf(null), providerOf(null), providerOf(null), new ObjectMapper());

        List<RagEvaluationService.EvalCase> dataset = service.loadDefaultDataset();
        assertEquals(44, dataset.size());
        assertTrue(dataset.stream().anyMatch(c -> "multi_hop".equals(c.getCategory())));
        assertTrue(dataset.stream().anyMatch(c -> "negative_trap".equals(c.getCategory()) && !c.isAnswerable()));
        assertTrue(dataset.stream().anyMatch(c -> c.getExpectedSources() != null
                && c.getExpectedSources().contains("MQTT物联网通信协议与心跳重连实战.md")));
        assertTrue(dataset.stream().anyMatch(c -> c.getExpectedSources() != null
                && c.getExpectedSources().contains("ESP32与STM32低功耗边缘网关数据采集设计.md")));
    }

    @Test
    void computesNdcgContextPrecisionAndAtomicClaimJudgeOutcome() {
        RagEvaluationService service = new RagEvaluationService(
                providerOf(null), new HybridRagRetriever(providerOf(null)),
                providerOf(null), providerOf(null), providerOf(null), new ObjectMapper());

        RagEvaluationService.EvalCase evalCase = new RagEvaluationService.EvalCase(
                "q1", "exact_term", "Redis 持久化",
                List.of("Redis08_持久化.md"), List.of("RDB", "AOF"), true);

        List<Document> docs = List.of(
                new Document("d1", "RDB 与 AOF 对比", Map.of("source_filename", "Redis08_持久化.md")),
                new Document("d2", "无关干扰", Map.of("source_filename", "other.md")));

        double ndcg = service.computeNdcgAtK(docs, evalCase, 5);
        double ctxPrec = service.computeContextPrecision(docs, evalCase, 5);
        assertEquals(1.0, ndcg, 0.001);
        assertEquals(1.0, ctxPrec, 0.001);

        String judgeJson = """
                {"totalClaims": 4, "supportedClaims": 3, "unsupportedClaims": ["未提及的集群阈值"], "faithfulness": 4, "answerRelevance": 5, "refusalCorrect": true, "reason": "基本忠实"}
                """;
        RagEvaluationService.GenerationCaseOutcome outcome = service.parseJudgeResponse(
                judgeJson, evalCase, "回答", false);
        assertEquals(4, outcome.getTotalClaims());
        assertEquals(3, outcome.getSupportedClaims());
        assertEquals(0.75, outcome.getClaimFaithfulness(), 0.001);
        assertEquals(1, outcome.getUnsupportedClaims().size());
    }

    @Test
    void executesAsyncEvaluationJobToCompletion() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(new Document("d1", "RDB AOF 持久化", Map.of("source_filename", "Redis08_持久化.md"))));

        RagEvaluationService service = new RagEvaluationService(
                providerOf(vectorStore),
                new HybridRagRetriever(providerOf(null)),
                providerOf(null),
                providerOf(null),
                providerOf(null),
                new ObjectMapper());

        RagEvaluationService.EvalCase c1 = new RagEvaluationService.EvalCase(
                "q1", "exact_term", "Redis 持久化",
                List.of("Redis08_持久化.md"), List.of("RDB", "AOF"), true);

        RagEvaluationService.EvalJobStatus job = service.startAsyncEvaluation(
                7L, List.of("naive"), List.of(c1), 5, false, 2);

        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5);
        while (!"COMPLETED".equals(job.getStatus()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(30);
        }

        assertEquals("COMPLETED", job.getStatus());
        assertEquals(1, job.getCompletedModes());
        assertNotNull(job.getReport());
        assertFalse(job.getReport().isEmpty());
    }

    @Test
    void aggregatesCategoryMetricsAndBypassesRetrievalCache() {
        VectorStore vectorStore = mock(VectorStore.class);
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(new Document("d1", "MQTT QoS1 消息重传机制", Map.of("source_filename", "mqtt.md"))));

        com.lumibee.hive.rag.RagRetrievalCacheService cacheService = mock(com.lumibee.hive.rag.RagRetrievalCacheService.class);
        HybridRagRetriever retriever = new HybridRagRetriever(
                providerOf((com.lumibee.hive.rag.QueryRewriter) null),
                providerOf((com.lumibee.hive.rag.DashScopeRerankClient) null),
                "hivelumi_knowledge",
                providerOf(new com.lumibee.hive.rag.QueryRouter()),
                providerOf((com.lumibee.hive.mapper.RagParentChunkMapper) null),
                providerOf(cacheService));

        RagEvaluationService service = new RagEvaluationService(
                providerOf(vectorStore),
                retriever,
                providerOf(null),
                providerOf(null),
                providerOf(null),
                new ObjectMapper());

        RagEvaluationService.EvalCase c1 = new RagEvaluationService.EvalCase(
                "q1", "exact_term", "MQTT QoS1 机制",
                List.of("mqtt.md"), List.of("QoS1"), true);
        RagEvaluationService.EvalCase c2 = new RagEvaluationService.EvalCase(
                "q2", "out_of_domain", "微波炉如何维修",
                List.of(), List.of(), false);

        Map<String, Object> report = service.evaluate(9L, List.of("hybrid"), List.of(c1, c2), 5);
        @SuppressWarnings("unchecked")
        Map<String, RagEvaluationService.ModeMetrics> results =
                (Map<String, RagEvaluationService.ModeMetrics>) report.get("results");
        RagEvaluationService.ModeMetrics metrics = results.get("hybrid");
        assertNotNull(metrics.getCategoryMetrics());
        assertEquals(1, metrics.getCategoryMetrics().get("exact_term").getTotalCases());
        assertEquals(1.0, metrics.getCategoryMetrics().get("exact_term").getHitRateAt1(), 0.001);
        assertEquals(1, metrics.getCategoryMetrics().get("out_of_domain").getOutOfDomainCases());
        org.mockito.Mockito.verify(cacheService, org.mockito.Mockito.never())
                .get(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong());
    }
}

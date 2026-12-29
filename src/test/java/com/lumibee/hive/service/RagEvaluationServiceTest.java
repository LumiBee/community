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
    void loadsExpanded64CaseDatasetAnd16MultiturnCases() {
        RagEvaluationService service = new RagEvaluationService(
                providerOf(null), new HybridRagRetriever(providerOf(null)),
                providerOf(null), providerOf(null), providerOf(null), new ObjectMapper());

        List<RagEvaluationService.EvalCase> dataset = service.loadDefaultDataset();
        assertEquals(64, dataset.size());
        long iotCount = dataset.stream().filter(c -> c.getDomain() != null && c.getDomain().startsWith("iot")).count();
        assertTrue(iotCount >= 48, "IoT 题占比应 >= 75%, 实际: " + iotCount);
        assertTrue(dataset.stream().anyMatch(c -> "multi_hop".equals(c.getCategory())
                && c.getEvidenceGroups() != null && c.getEvidenceGroups().size() >= 2));
        assertTrue(dataset.stream().anyMatch(c -> "negative_trap".equals(c.getCategory()) && !c.isAnswerable()));

        List<RagEvaluationService.EvalCase> multiturn = service.loadMultiturnDataset();
        assertEquals(16, multiturn.size());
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

        // 单文档多别名不得抬高 IDCG 导致 NDCG 假倒挂
        RagEvaluationService.EvalCase aliasedCase = new RagEvaluationService.EvalCase(
                "q-alias", "exact_term", "Redis 持久化",
                List.of("Redis08_持久化.md", "Redis08_持久化", "持久化指南"), List.of("RDB"), true);
        assertEquals(1.0, service.computeNdcgAtK(docs, aliasedCase, 5), 0.001);

        double[] alce = service.computeAlceCitationMetrics(
                "Redis 支持 RDB 和 AOF 持久化 [1]。",
                List.of(com.lumibee.hive.dto.RagCitationDTO.builder().index(1).sourceName("Redis08_持久化.md").build()),
                evalCase);
        assertEquals(1.0, alce[0], 0.001);
        assertEquals(1.0, alce[1], 0.001);
        assertEquals(1.0, alce[2], 0.001);
        assertEquals(1.0, service.computeKeyPointRecall("Redis 支持 RDB 和 AOF。", evalCase), 0.001);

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
        org.mockito.Mockito.verify(cacheService, org.mockito.Mockito.never())
                .get(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void judgeEvaluationCoversAllFiveCitationsWithoutTruncatingFifthSource() {
        RagChatService chatService = mock(RagChatService.class);
        org.springframework.ai.chat.client.ChatClient.Builder builder = mock(org.springframework.ai.chat.client.ChatClient.Builder.class);
        org.springframework.ai.chat.client.ChatClient judgeClient = mock(org.springframework.ai.chat.client.ChatClient.class);
        org.springframework.ai.chat.client.ChatClient.ChatClientRequestSpec reqSpec = mock(org.springframework.ai.chat.client.ChatClient.ChatClientRequestSpec.class);
        org.springframework.ai.chat.client.ChatClient.CallResponseSpec callSpec = mock(org.springframework.ai.chat.client.ChatClient.CallResponseSpec.class);

        when(builder.build()).thenReturn(judgeClient);
        when(judgeClient.prompt()).thenReturn(reqSpec);
        when(reqSpec.options(any())).thenReturn(reqSpec);
        when(reqSpec.system(any(String.class))).thenReturn(reqSpec);
        org.mockito.ArgumentCaptor<String> userInputCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        when(reqSpec.user(userInputCaptor.capture())).thenReturn(reqSpec);
        when(reqSpec.call()).thenReturn(callSpec);
        when(callSpec.content()).thenReturn(
                "{\"totalClaims\": 2, \"supportedClaims\": 2, \"unsupportedClaims\": [], \"faithfulness\": 5, \"answerRelevance\": 5, \"refusalCorrect\": true, \"reason\": \"全部命中\"}");

        when(chatService.generateSingleTurnAnswer(any(), any(), any())).thenReturn("完整回答 [5]");

        VectorStore vectorStore = mock(VectorStore.class);
        List<Document> fiveDocs = List.of(
                new Document("d1", "片段一", Map.of("source_filename", "doc1.md")),
                new Document("d2", "片段二", Map.of("source_filename", "doc2.md")),
                new Document("d3", "片段三", Map.of("source_filename", "doc3.md")),
                new Document("d4", "片段四", Map.of("source_filename", "doc4.md")),
                new Document("d5", "第五篇核心结论包含关键数据 0xA001", Map.of("source_filename", "doc5.md")));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(fiveDocs);

        RagEvaluationService service = new RagEvaluationService(
                providerOf(vectorStore),
                new HybridRagRetriever(providerOf(null)),
                providerOf(chatService),
                providerOf(builder),
                providerOf(null),
                new ObjectMapper());

        RagEvaluationService.EvalCase c1 = new RagEvaluationService.EvalCase(
                "q1", "exact_term", "校验码计算", List.of("doc5.md"), List.of("0xA001"), true);

        service.evaluate(1L, List.of("naive"), List.of(c1), 5, true, 1);
        String sentToJudge = userInputCaptor.getValue();
        assertTrue(sentToJudge.contains("[5] 来源：《doc5.md》"));
        assertTrue(sentToJudge.contains("第五篇核心结论包含关键数据 0xA001"));
    }
}

package com.lumibee.hive.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DashScopeRerankClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void extractBestWindowPreservesHeaderAndCentersAroundMatchedKeyword() {
        DashScopeRerankClient client = new DashScopeRerankClient(
                objectMapper, "auto", "", "qwen3.7-text-rerank", "", "Qwen/Qwen3-Reranker-8B", true, 0.13);

        String filler = "基础介绍填充文本。".repeat(250);
        String target = "关键排查点：MaxDirectMemorySize 堆外内存溢出需要核对 Netty PooledByteBufAllocator。";
        String longDoc = "[文档: JVM调优.md > 堆外内存]\n" + filler + target + "后续说明。".repeat(100);

        String window = client.extractBestWindow(longDoc, "MaxDirectMemorySize 堆外内存", 600);
        assertTrue(window.startsWith("[文档: JVM调优.md > 堆外内存]\n"));
        assertTrue(window.contains("MaxDirectMemorySize"));
        assertTrue(window.length() <= 600);
    }

    @Test
    void parseRerankResultsAppliesScoreGapCutoff() throws Exception {
        DashScopeRerankClient client = new DashScopeRerankClient(
                objectMapper, "auto", "", "qwen3.7-text-rerank", "", "Qwen/Qwen3-Reranker-8B", true, 0.13);

        Document d0 = new Document("d0", "强相关核心内容", Map.of());
        Document d1 = new Document("d1", "次相关补充内容", Map.of());
        Document d2 = new Document("d2", "尾部弱相关噪声（虽然高于0.13但远低于top1）", Map.of());

        String json = """
                [
                  {"index": 0, "relevance_score": 0.90},
                  {"index": 1, "relevance_score": 0.55},
                  {"index": 2, "relevance_score": 0.20}
                ]
                """;
        JsonNode results = objectMapper.readTree(json);
        DashScopeRerankClient.RerankOutcome outcome = client.parseRerankResults(results, List.of(d0, d1, d2), 5, true);

        assertTrue(outcome.isApplied());
        // top1=0.90, 0.90 * 0.38 = 0.342 -> d2(0.20) 应被悬崖截断
        assertEquals(2, outcome.getDocuments().size());
        assertEquals("d0", outcome.getDocuments().get(0).getId());
        assertEquals("d1", outcome.getDocuments().get(1).getId());
    }
}

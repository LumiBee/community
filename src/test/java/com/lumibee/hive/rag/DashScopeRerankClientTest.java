package com.lumibee.hive.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DashScopeRerankClientTest {

    @Test
    void extractBestWindowSelectsHighestNgramDensityRegion() {
        DashScopeRerankClient client = new DashScopeRerankClient(
                new ObjectMapper(), "auto", "", "qwen3.7-text-rerank", "", "Qwen/Qwen3-Reranker-8B", true, 0.13);

        String filler = "通用系统架构设计与部署背景介绍。".repeat(40);
        String dense = "Modbus-RTU 帧格式在 RS-485 半双工总线中通过 CRC-16 校验码检测误码。";
        String text = "[文档: modbus.md > 校验]\n" + filler + "Modbus 概述。" + filler + dense + filler;

        String window = client.extractBestWindow(text, "Modbus-RTU CRC-16 校验码", 400);
        assertTrue(window.startsWith("[文档: modbus.md > 校验]\n"));
        assertTrue(window.contains("CRC-16 校验码检测误码"));
    }

    @Test
    void parseRerankResultsReturnsUnappliedForMalformedPayload() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        DashScopeRerankClient client = new DashScopeRerankClient(
                mapper, "auto", "", "qwen3.7-text-rerank", "", "Qwen/Qwen3-Reranker-8B", true, 0.13);

        List<Document> candidates = List.of(new Document("d1", "content", Map.of()));
        var malformed = mapper.readTree("[{\"bad\": 1}, {\"index\": 99, \"relevance_score\": 0.9}]");
        DashScopeRerankClient.RerankOutcome outcome = client.parseRerankResults(malformed, candidates, 5, true);
        assertFalse(outcome.isApplied());
    }
}

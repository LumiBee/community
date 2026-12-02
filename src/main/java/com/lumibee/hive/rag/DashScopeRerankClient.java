package com.lumibee.hive.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.log4j.Log4j2;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 多平台文本重排序客户端：
 * - 主通道（SiliconFlow）：默认使用 Qwen/Qwen3-Reranker-8B（32K 上下文）
 * - 备选通道（DashScope）：默认使用 qwen3.7-text-rerank（0.5元/百万Token）
 * 当 provider=auto 时优先走已配置 Key 的硅基流动，异常或未配置时自动降级到百炼，均不可用时回退 RRF 排序。
 */
@Component
@Log4j2
public class DashScopeRerankClient {

    private static final String DASHSCOPE_RERANK_ENDPOINT =
            "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank";
    private static final String SILICONFLOW_RERANK_ENDPOINT =
            "https://api.siliconflow.cn/v1/rerank";
    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_DOC_CHARS = 1800;

    private final OkHttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String provider;
    private final String dashScopeApiKey;
    private final String dashScopeModel;
    private final String siliconFlowApiKey;
    private final String siliconFlowModel;
    private final boolean enabled;
    private final double minScore;

    public DashScopeRerankClient(
            ObjectMapper objectMapper,
            @Value("${rag.rerank.provider:auto}") String provider,
            @Value("${spring.ai.dashscope.api-key:${DASHSCOPE_API_KEY:}}") String dashScopeApiKey,
            @Value("${rag.rerank.model:qwen3.7-text-rerank}") String dashScopeModel,
            @Value("${rag.rerank.siliconflow.api-key:${SILICONFLOW_API_KEY:}}") String siliconFlowApiKey,
            @Value("${rag.rerank.siliconflow.model:Qwen/Qwen3-Reranker-8B}") String siliconFlowModel,
            @Value("${rag.rerank.enabled:true}") boolean enabled,
            @Value("${rag.rerank.min-score:0.13}") double minScore) {
        this.objectMapper = objectMapper;
        this.provider = provider != null ? provider.trim().toLowerCase() : "auto";
        this.dashScopeApiKey = dashScopeApiKey;
        this.dashScopeModel = dashScopeModel;
        this.siliconFlowApiKey = siliconFlowApiKey;
        this.siliconFlowModel = siliconFlowModel;
        this.enabled = enabled;
        this.minScore = minScore;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build();
    }

    @Data
    @AllArgsConstructor
    public static class RerankOutcome {
        private boolean applied;
        private List<Document> documents;
        private Map<String, Double> scoreByDocKey;
    }

    private boolean hasSiliconFlowKey() {
        return siliconFlowApiKey != null && !siliconFlowApiKey.isBlank();
    }

    private boolean hasDashScopeKey() {
        return dashScopeApiKey != null && !dashScopeApiKey.isBlank();
    }

    public boolean isAvailable() {
        if (!enabled) {
            return false;
        }
        return switch (provider) {
            case "siliconflow" -> hasSiliconFlowKey();
            case "dashscope" -> hasDashScopeKey();
            default -> hasSiliconFlowKey() || hasDashScopeKey();
        };
    }

    public double getMinScore() {
        return minScore;
    }

    public RerankOutcome rerank(
            String query,
            List<Document> candidates,
            int topK,
            boolean applyThresholdFilter) {

        if (!isAvailable() || query == null || query.isBlank() || candidates == null || candidates.isEmpty()) {
            return new RerankOutcome(false, candidates == null ? List.of() : candidates, Map.of());
        }

        List<String> docTexts = new ArrayList<>(candidates.size());
        for (Document doc : candidates) {
            String text = doc.getText() != null ? doc.getText() : "";
            docTexts.add(text.length() > MAX_DOC_CHARS ? text.substring(0, MAX_DOC_CHARS) : text);
        }

        // 优先走硅基流动（provider=siliconflow 或 provider=auto 且已配置 SILICONFLOW_API_KEY）
        if (("siliconflow".equals(provider) || "auto".equals(provider)) && hasSiliconFlowKey()) {
            RerankOutcome sfOutcome = callSiliconFlow(query, candidates, docTexts, topK, applyThresholdFilter);
            if (sfOutcome.isApplied() || "siliconflow".equals(provider)) {
                return sfOutcome;
            }
            log.warn("SiliconFlow Rerank 失败，自动回退至阿里云百炼 ({})", dashScopeModel);
        }

        if (("dashscope".equals(provider) || "auto".equals(provider)) && hasDashScopeKey()) {
            return callDashScope(query, candidates, docTexts, topK, applyThresholdFilter);
        }

        return new RerankOutcome(false, candidates, Map.of());
    }

    private RerankOutcome callSiliconFlow(
            String query,
            List<Document> candidates,
            List<String> docTexts,
            int topK,
            boolean applyThresholdFilter) {
        try {
            Map<String, Object> payload = Map.of(
                    "model", siliconFlowModel,
                    "query", query,
                    "documents", docTexts,
                    "top_n", candidates.size(),
                    "return_documents", false);

            String jsonBody = objectMapper.writeValueAsString(payload);
            Request request = new Request.Builder()
                    .url(SILICONFLOW_RERANK_ENDPOINT)
                    .addHeader("Authorization", "Bearer " + siliconFlowApiKey)
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(jsonBody, JSON_MEDIA))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) {
                    log.warn("SiliconFlow Rerank 调用失败: HTTP {}", response.code());
                    return new RerankOutcome(false, candidates, Map.of());
                }
                JsonNode root = objectMapper.readTree(response.body().string());
                JsonNode results = root.path("results");
                return parseRerankResults(results, candidates, topK, applyThresholdFilter);
            }
        } catch (Exception e) {
            log.warn("SiliconFlow Rerank 异常: {}", e.getMessage());
            return new RerankOutcome(false, candidates, Map.of());
        }
    }

    private RerankOutcome callDashScope(
            String query,
            List<Document> candidates,
            List<String> docTexts,
            int topK,
            boolean applyThresholdFilter) {
        try {
            Map<String, Object> payload = Map.of(
                    "model", dashScopeModel,
                    "input", Map.of(
                            "query", query,
                            "documents", docTexts),
                    "parameters", Map.of(
                            "return_documents", false,
                            "top_n", candidates.size()));

            String jsonBody = objectMapper.writeValueAsString(payload);
            Request request = new Request.Builder()
                    .url(DASHSCOPE_RERANK_ENDPOINT)
                    .addHeader("Authorization", "Bearer " + dashScopeApiKey)
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(jsonBody, JSON_MEDIA))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) {
                    log.warn("DashScope Rerank 调用失败: HTTP {}", response.code());
                    return new RerankOutcome(false, candidates, Map.of());
                }
                JsonNode root = objectMapper.readTree(response.body().string());
                JsonNode results = root.path("output").path("results");
                return parseRerankResults(results, candidates, topK, applyThresholdFilter);
            }
        } catch (Exception e) {
            log.warn("DashScope Rerank 异常，回退 RRF 排序结果: {}", e.getMessage());
            return new RerankOutcome(false, candidates, Map.of());
        }
    }

    private RerankOutcome parseRerankResults(
            JsonNode results,
            List<Document> candidates,
            int topK,
            boolean applyThresholdFilter) {
        if (results == null || !results.isArray() || results.isEmpty()) {
            return new RerankOutcome(false, candidates, Map.of());
        }

        List<ScoredEntry> scoredEntries = new ArrayList<>();
        Map<String, Double> scoreByKey = new HashMap<>();

        for (JsonNode item : results) {
            int idx = item.path("index").asInt(-1);
            double score = item.path("relevance_score").asDouble(0.0);
            if (idx < 0 || idx >= candidates.size()) {
                continue;
            }
            Document orig = candidates.get(idx);
            String key = keyOf(orig);
            scoreByKey.put(key, score);
            if (!applyThresholdFilter || score >= minScore) {
                scoredEntries.add(new ScoredEntry(orig, score));
            }
        }

        scoredEntries.sort(Comparator.comparingDouble(ScoredEntry::score).reversed());
        List<Document> reranked = scoredEntries.stream()
                .limit(Math.max(1, topK))
                .map(entry -> Document.builder()
                        .id(entry.doc().getId())
                        .text(entry.doc().getText())
                        .metadata(entry.doc().getMetadata())
                        .score(entry.score())
                        .build())
                .toList();

        return new RerankOutcome(true, reranked, scoreByKey);
    }

    private String keyOf(Document doc) {
        if (doc.getId() != null && !doc.getId().isBlank()) {
            return doc.getId();
        }
        String text = doc.getText() != null ? doc.getText() : "";
        return String.valueOf(text.hashCode());
    }

    private record ScoredEntry(Document doc, double score) {
    }
}

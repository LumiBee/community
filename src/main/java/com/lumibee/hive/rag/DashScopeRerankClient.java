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
 * 阿里云百炼文本重排序客户端（gte-rerank-v2）：
 * 对 RRF 融合后的候选片段执行 Cross-Encoder 精排与低置信度过滤，提升 Top-1 准确率并抑制库外误召回。
 */
@Component
@Log4j2
public class DashScopeRerankClient {

    private static final String RERANK_ENDPOINT =
            "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank";
    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_DOC_CHARS = 1800;

    private final OkHttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final String model;
    private final boolean enabled;
    private final double minScore;

    public DashScopeRerankClient(
            ObjectMapper objectMapper,
            @Value("${spring.ai.dashscope.api-key:${DASHSCOPE_API_KEY:}}") String apiKey,
            @Value("${rag.rerank.model:gte-rerank-v2}") String model,
            @Value("${rag.rerank.enabled:true}") boolean enabled,
            @Value("${rag.rerank.min-score:0.13}") double minScore) {
        this.objectMapper = objectMapper;
        this.apiKey = apiKey;
        this.model = model;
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

    public boolean isAvailable() {
        return enabled && apiKey != null && !apiKey.isBlank();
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

        try {
            Map<String, Object> payload = Map.of(
                    "model", model,
                    "input", Map.of(
                            "query", query,
                            "documents", docTexts),
                    "parameters", Map.of(
                            "return_documents", false,
                            "top_n", candidates.size()));

            String jsonBody = objectMapper.writeValueAsString(payload);
            Request request = new Request.Builder()
                    .url(RERANK_ENDPOINT)
                    .addHeader("Authorization", "Bearer " + apiKey)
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
                if (!results.isArray() || results.isEmpty()) {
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
        } catch (Exception e) {
            log.warn("DashScope Rerank 异常，回退 RRF 排序结果: {}", e.getMessage());
            return new RerankOutcome(false, candidates, Map.of());
        }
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

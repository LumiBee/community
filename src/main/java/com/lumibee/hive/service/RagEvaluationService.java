package com.lumibee.hive.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.rag.HybridRagRetriever;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RAG 检索消融实验与量化评测服务：
 * 在相同测试集与知识库索引上对比 bm25 / naive / hybrid / advanced 四种检索策略，
 * 计算 HitRate@1/3/5、MRR@5、关键词覆盖率及检索延迟（平均 / P95）。
 */
@Service
@Log4j2
public class RagEvaluationService {

    private static final List<String> DEFAULT_MODES = List.of("bm25", "naive", "hybrid", "advanced");

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final HybridRagRetriever hybridRagRetriever;
    private final ObjectMapper objectMapper;

    public RagEvaluationService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectMapper objectMapper) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.hybridRagRetriever = hybridRagRetriever;
        this.objectMapper = objectMapper;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvalCase {
        private String id;
        private String category;
        private String question;
        private List<String> expectedSources;
        private List<String> expectedKeywords;
        private boolean answerable = true;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class CaseEvalOutcome {
        private String id;
        private String category;
        private String question;
        private boolean hitAt1;
        private boolean hitAt3;
        private boolean hitAt5;
        private double reciprocalRank;
        private double keywordCoverage;
        private long latencyMs;
        private String rewrittenQuery;
        private List<String> retrievedSources;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class ModeMetrics {
        private String mode;
        private int totalCases;
        private int answerableCases;
        private int outOfDomainCases;
        private int outOfDomainRejected;
        private double outOfDomainRejectionRate;
        private double hitRateAt1;
        private double hitRateAt3;
        private double hitRateAt5;
        private double mrrAt5;
        private double avgKeywordCoverage;
        private double avgLatencyMs;
        private long p95LatencyMs;
        private List<CaseEvalOutcome> details;
    }

    public List<EvalCase> loadDefaultDataset() {
        ClassPathResource resource = new ClassPathResource("rag/eval-dataset.json");
        if (!resource.exists()) {
            return List.of();
        }
        try (InputStream is = resource.getInputStream()) {
            return objectMapper.readValue(is, new TypeReference<List<EvalCase>>() {});
        } catch (Exception e) {
            log.warn("加载默认 RAG 评测数据集失败: {}", e.getMessage());
            return List.of();
        }
    }

    public Map<String, Object> evaluate(Long userId, List<String> requestedModes, List<EvalCase> customCases, int topK) {
        VectorStore vectorStore = vectorStoreProvider.getIfAvailable();
        if (vectorStore == null) {
            throw new IllegalStateException("Elasticsearch 向量库未启动，无法执行检索评测");
        }

        List<EvalCase> cases = (customCases != null && !customCases.isEmpty())
                ? customCases
                : loadDefaultDataset();
        if (cases.isEmpty()) {
            throw new IllegalArgumentException("评测数据集为空");
        }

        List<String> modes = (requestedModes != null && !requestedModes.isEmpty())
                ? requestedModes
                : DEFAULT_MODES;
        int k = topK > 0 ? topK : 5;

        Map<String, ModeMetrics> metricsByMode = new LinkedHashMap<>();
        for (String mode : modes) {
            metricsByMode.put(mode, evaluateSingleMode(vectorStore, userId, mode, cases, k));
        }

        return Map.of(
                "topK", k,
                "caseCount", cases.size(),
                "modes", modes,
                "results", metricsByMode);
    }

    private ModeMetrics evaluateSingleMode(
            VectorStore vectorStore, Long userId, String mode, List<EvalCase> cases, int topK) {

        List<CaseEvalOutcome> details = new ArrayList<>();
        List<Long> latencies = new ArrayList<>();
        int answerableCount = 0;
        int outOfDomainCount = 0;
        int outOfDomainRejected = 0;
        int hit1 = 0;
        int hit3 = 0;
        int hit5 = 0;
        double sumRr = 0.0;
        double sumKeywordCov = 0.0;

        for (EvalCase evalCase : cases) {
            HybridRagRetriever.RetrievalResult result = hybridRagRetriever.retrieve(
                    vectorStore, evalCase.getQuestion(), userId, null, mode, topK);

            List<Document> docs = result.getDocuments() != null ? result.getDocuments() : List.of();
            latencies.add(result.getLatencyMs());

            List<String> retrievedSources = docs.stream()
                    .map(d -> String.valueOf(d.getMetadata().getOrDefault("source_filename", "")))
                    .toList();

            int firstRelevantRank = findFirstRelevantRank(docs, evalCase);
            boolean h1 = firstRelevantRank == 1;
            boolean h3 = firstRelevantRank > 0 && firstRelevantRank <= 3;
            boolean h5 = firstRelevantRank > 0 && firstRelevantRank <= 5;
            double rr = firstRelevantRank > 0 ? 1.0 / firstRelevantRank : 0.0;
            double kwCov = computeKeywordCoverage(docs, evalCase.getExpectedKeywords());

            if (evalCase.isAnswerable()) {
                answerableCount++;
                if (h1) hit1++;
                if (h3) hit3++;
                if (h5) hit5++;
                sumRr += rr;
                sumKeywordCov += kwCov;
            } else {
                outOfDomainCount++;
                boolean rejected = docs.isEmpty() || isLowConfidence(docs);
                if (rejected) {
                    outOfDomainRejected++;
                }
            }

            details.add(CaseEvalOutcome.builder()
                    .id(evalCase.getId())
                    .category(evalCase.getCategory())
                    .question(evalCase.getQuestion())
                    .hitAt1(h1)
                    .hitAt3(h3)
                    .hitAt5(h5)
                    .reciprocalRank(round4(rr))
                    .keywordCoverage(round4(kwCov))
                    .latencyMs(result.getLatencyMs())
                    .rewrittenQuery(result.getRewrittenQuery())
                    .retrievedSources(retrievedSources)
                    .build());
        }

        double denom = Math.max(1, answerableCount);
        double oodRate = outOfDomainCount > 0 ? round4((double) outOfDomainRejected / outOfDomainCount) : 1.0;
        double avgLatency = latencies.stream().mapToLong(Long::longValue).average().orElse(0.0);
        Collections.sort(latencies);
        long p95 = latencies.isEmpty() ? 0L : latencies.get((int) Math.min(latencies.size() - 1, Math.floor(latencies.size() * 0.95)));

        return ModeMetrics.builder()
                .mode(mode)
                .totalCases(cases.size())
                .answerableCases(answerableCount)
                .outOfDomainCases(outOfDomainCount)
                .outOfDomainRejected(outOfDomainRejected)
                .outOfDomainRejectionRate(oodRate)
                .hitRateAt1(round4(hit1 / denom))
                .hitRateAt3(round4(hit3 / denom))
                .hitRateAt5(round4(hit5 / denom))
                .mrrAt5(round4(sumRr / denom))
                .avgKeywordCoverage(round4(sumKeywordCov / denom))
                .avgLatencyMs(Math.round(avgLatency * 10.0) / 10.0)
                .p95LatencyMs(p95)
                .details(details)
                .build();
    }

    private int findFirstRelevantRank(List<Document> docs, EvalCase evalCase) {
        List<String> expectedSources = evalCase.getExpectedSources() != null ? evalCase.getExpectedSources() : List.of();
        List<String> expectedKeywords = evalCase.getExpectedKeywords() != null ? evalCase.getExpectedKeywords() : List.of();

        for (int i = 0; i < docs.size(); i++) {
            Document doc = docs.get(i);
            String rawSource = String.valueOf(doc.getMetadata().getOrDefault("source_filename", ""));
            String source = decodeSafely(rawSource).toLowerCase(Locale.ROOT);
            String text = (doc.getText() != null ? doc.getText() : "").toLowerCase(Locale.ROOT);

            boolean sourceMatch = expectedSources.isEmpty() || expectedSources.stream()
                    .anyMatch(s -> source.contains(s.toLowerCase(Locale.ROOT)));
            boolean keywordMatch = expectedKeywords.isEmpty() || expectedKeywords.stream()
                    .anyMatch(kw -> text.contains(kw.toLowerCase(Locale.ROOT)));

            if (sourceMatch && keywordMatch) {
                return i + 1;
            }
        }
        return 0;
    }

    private double computeKeywordCoverage(List<Document> docs, List<String> expectedKeywords) {
        if (expectedKeywords == null || expectedKeywords.isEmpty()) {
            return 1.0;
        }
        StringBuilder combined = new StringBuilder();
        for (Document doc : docs) {
            if (doc.getText() != null) {
                combined.append(doc.getText().toLowerCase(Locale.ROOT)).append('\n');
            }
        }
        String text = combined.toString();
        long matched = expectedKeywords.stream()
                .filter(kw -> text.contains(kw.toLowerCase(Locale.ROOT)))
                .count();
        return (double) matched / expectedKeywords.size();
    }

    private boolean isLowConfidence(List<Document> docs) {
        Double topScore = docs.get(0).getScore();
        return topScore != null && topScore < 0.45;
    }

    private String decodeSafely(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return value;
        }
    }

    private double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}

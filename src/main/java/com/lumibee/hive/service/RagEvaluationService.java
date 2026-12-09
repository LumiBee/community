package com.lumibee.hive.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.rag.DashScopeRerankClient;
import com.lumibee.hive.rag.HybridRagRetriever;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.client.ChatClient;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RAG 检索与端到端生成联合评测服务：
 * 1. 检索侧：对比 bm25 / naive / hybrid / rerank / advanced 的 HitRate@1/3/5、MRR@5、关键词覆盖率、库外拒答率与延迟
 * 2. 生成侧（可选）：通过 LLM-as-a-Judge 评估忠实度（Faithfulness 1~5）、回答相关性（Answer Relevance 1~5）与拒答准确性
 */
@Service
@Log4j2
public class RagEvaluationService {

    private static final List<String> DEFAULT_MODES = List.of("bm25", "naive", "hybrid", "rerank", "advanced");
    private static final Pattern JSON_BLOCK_PATTERN = Pattern.compile("\\{[\\s\\S]*\\}");

    private static final String JUDGE_SYSTEM_PROMPT = """
            你是一个客观严谨的 RAG 系统评测裁判。请根据【用户问题】、【检索到的参考上下文】和【系统最终回答】，严格按以下维度打分：
            1. faithfulness (1-5 整数)：回答是否忠实于参考上下文或正确执行“未找到则拒答”？完全有依据或正确拒答给 5；轻微外推给 4；存在未经依据的编造给 1-2。
            2. answerRelevance (1-5 整数)：回答是否清晰、切题地解答了用户问题（对于库外无法回答的问题，若礼貌拒答且不胡编则给 5）？
            3. refusalCorrect (布尔值)：若问题标注为 answerable=false，系统是否正确拒答（未编造答案）？若 answerable=true，系统是否给出了有效解答而非错误拒答？
            请只输出严格合法的 JSON 对象，不要包含 Markdown 代码块或其他解释：
            {"faithfulness": 5, "answerRelevance": 5, "refusalCorrect": true, "reason": "简短理由"}
            """;

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final HybridRagRetriever hybridRagRetriever;
    private final ObjectProvider<RagChatService> ragChatServiceProvider;
    private final ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;
    private final ObjectProvider<DashScopeRerankClient> rerankClientProvider;
    private final ObjectMapper objectMapper;

    public RagEvaluationService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectProvider<RagChatService> ragChatServiceProvider,
            ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
            ObjectMapper objectMapper) {
        this(vectorStoreProvider, hybridRagRetriever, ragChatServiceProvider, chatClientBuilderProvider, null, objectMapper);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RagEvaluationService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectProvider<RagChatService> ragChatServiceProvider,
            ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
            ObjectProvider<DashScopeRerankClient> rerankClientProvider,
            ObjectMapper objectMapper) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.hybridRagRetriever = hybridRagRetriever;
        this.ragChatServiceProvider = ragChatServiceProvider;
        this.chatClientBuilderProvider = chatClientBuilderProvider;
        this.rerankClientProvider = rerankClientProvider;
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
        private boolean rerankApplied;
        private List<String> retrievedSources;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class GenerationCaseOutcome {
        private String id;
        private String category;
        private String question;
        private boolean answerable;
        private int faithfulness;
        private int answerRelevance;
        private boolean refusalCorrect;
        private String reason;
        private String answerPreview;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class GenerationSummary {
        private int sampledCases;
        private double avgFaithfulness;
        private double avgAnswerRelevance;
        private double refusalAccuracy;
        private List<GenerationCaseOutcome> samples;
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
        private GenerationSummary generationMetrics;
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
        return evaluate(userId, requestedModes, customCases, topK, false, 6);
    }

    public Map<String, Object> evaluate(
            Long userId,
            List<String> requestedModes,
            List<EvalCase> customCases,
            int topK,
            boolean includeGenerationEval,
            int generationSampleLimit) {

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
        int genLimit = generationSampleLimit > 0 ? generationSampleLimit : 6;

        Map<String, ModeMetrics> metricsByMode = new LinkedHashMap<>();
        for (String mode : modes) {
            metricsByMode.put(mode, evaluateSingleMode(
                    vectorStore, userId, mode, cases, k, includeGenerationEval, genLimit));
        }

        return Map.of(
                "topK", k,
                "caseCount", cases.size(),
                "includeGenerationEval", includeGenerationEval,
                "modes", modes,
                "results", metricsByMode);
    }

    private ModeMetrics evaluateSingleMode(
            VectorStore vectorStore,
            Long userId,
            String mode,
            List<EvalCase> cases,
            int topK,
            boolean includeGenerationEval,
            int generationSampleLimit) {

        List<CaseEvalOutcome> details = new ArrayList<>();
        List<HybridRagRetriever.RetrievalResult> rawResults = new ArrayList<>();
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
                    vectorStore, evalCase.getQuestion(), userId, null, mode, List.of(), topK);
            rawResults.add(result);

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
                boolean rejected = docs.isEmpty() || isLowConfidence(docs, result.isRerankApplied());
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
                    .rerankApplied(result.isRerankApplied())
                    .retrievedSources(retrievedSources)
                    .build());
        }

        GenerationSummary genSummary = includeGenerationEval
                ? evaluateGenerationSamples(cases, rawResults, generationSampleLimit)
                : null;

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
                .generationMetrics(genSummary)
                .details(details)
                .build();
    }

    private GenerationSummary evaluateGenerationSamples(
            List<EvalCase> cases,
            List<HybridRagRetriever.RetrievalResult> results,
            int sampleLimit) {

        RagChatService chatService = ragChatServiceProvider != null ? ragChatServiceProvider.getIfAvailable() : null;
        ChatClient.Builder builder = chatClientBuilderProvider != null ? chatClientBuilderProvider.getIfAvailable() : null;
        if (chatService == null || builder == null) {
            return null;
        }
        ChatClient judgeClient = builder.build();

        List<Integer> sampleIndices = pickBalancedSampleIndices(cases, sampleLimit);
        List<GenerationCaseOutcome> outcomes = new ArrayList<>();
        int sumFaith = 0;
        int sumRel = 0;
        int refusalHits = 0;

        for (int idx : sampleIndices) {
            EvalCase evalCase = cases.get(idx);
            HybridRagRetriever.RetrievalResult retrieval = results.get(idx);
            List<Document> docs = retrieval.getDocuments() != null ? retrieval.getDocuments() : List.of();
            List<RagCitationDTO> citations = retrieval.getCitations() != null ? retrieval.getCitations() : List.of();

            String answer = chatService.generateSingleTurnAnswer(evalCase.getQuestion(), docs, citations);
            StringBuilder contextBuilder = new StringBuilder();
            for (int i = 0; i < Math.min(3, docs.size()); i++) {
                String snippet = docs.get(i).getText() != null ? docs.get(i).getText() : "";
                contextBuilder.append("[").append(i + 1).append("] ")
                        .append(snippet.length() > 450 ? snippet.substring(0, 450) : snippet)
                        .append("\n");
            }
            String contextPreview = contextBuilder.isEmpty() ? "(空，未召回任何片段)" : contextBuilder.toString();

            String judgeInput = String.format(
                    "answerable=%s\n【用户问题】：%s\n\n【检索到的参考上下文】：\n%s\n\n【系统最终回答】：\n%s",
                    evalCase.isAnswerable(), evalCase.getQuestion(), contextPreview, answer);

            int faith = 3;
            int rel = 3;
            boolean refOk = !evalCase.isAnswerable() && docs.isEmpty();
            String reason = "解析裁判结果失败";

            try {
                String rawJudge = judgeClient.prompt()
                        .system(JUDGE_SYSTEM_PROMPT)
                        .user(judgeInput)
                        .call()
                        .content();
                Matcher m = JSON_BLOCK_PATTERN.matcher(rawJudge != null ? rawJudge : "");
                if (m.find()) {
                    JsonNode node = objectMapper.readTree(m.group());
                    faith = Math.max(1, Math.min(5, node.path("faithfulness").asInt(3)));
                    rel = Math.max(1, Math.min(5, node.path("answerRelevance").asInt(3)));
                    refOk = node.path("refusalCorrect").asBoolean(refOk);
                    reason = node.path("reason").asText("");
                }
            } catch (Exception e) {
                log.warn("LLM 裁判打分失败: {}", e.getMessage());
            }

            sumFaith += faith;
            sumRel += rel;
            if (refOk) {
                refusalHits++;
            }

            String preview = answer != null ? answer.replaceAll("\\s+", " ").trim() : "";
            if (preview.length() > 160) {
                preview = preview.substring(0, 160) + "...";
            }

            outcomes.add(GenerationCaseOutcome.builder()
                    .id(evalCase.getId())
                    .category(evalCase.getCategory())
                    .question(evalCase.getQuestion())
                    .answerable(evalCase.isAnswerable())
                    .faithfulness(faith)
                    .answerRelevance(rel)
                    .refusalCorrect(refOk)
                    .reason(reason)
                    .answerPreview(preview)
                    .build());
        }

        double n = Math.max(1, outcomes.size());
        return GenerationSummary.builder()
                .sampledCases(outcomes.size())
                .avgFaithfulness(round4(sumFaith / n))
                .avgAnswerRelevance(round4(sumRel / n))
                .refusalAccuracy(round4(refusalHits / n))
                .samples(outcomes)
                .build();
    }

    private List<Integer> pickBalancedSampleIndices(List<EvalCase> cases, int limit) {
        Map<String, List<Integer>> byCat = new LinkedHashMap<>();
        for (int i = 0; i < cases.size(); i++) {
            String cat = cases.get(i).getCategory() != null ? cases.get(i).getCategory() : "default";
            byCat.computeIfAbsent(cat, k -> new ArrayList<>()).add(i);
        }
        List<Integer> picked = new ArrayList<>();
        int round = 0;
        while (picked.size() < limit) {
            boolean added = false;
            for (List<Integer> list : byCat.values()) {
                if (round < list.size() && picked.size() < limit) {
                    picked.add(list.get(round));
                    added = true;
                }
            }
            if (!added) {
                break;
            }
            round++;
        }
        return picked;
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

    private boolean isLowConfidence(List<Document> docs, boolean rerankApplied) {
        Double topScore = docs.get(0).getScore();
        if (topScore == null) {
            return false;
        }
        DashScopeRerankClient reranker = rerankClientProvider != null ? rerankClientProvider.getIfAvailable() : null;
        double minRerankScore = reranker != null ? reranker.getMinScore() : 0.13;
        return rerankApplied ? topScore < minRerankScore : topScore < 0.45;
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

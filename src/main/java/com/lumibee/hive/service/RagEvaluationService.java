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
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RAG 检索与端到端生成联合评测服务：
 * - 检索侧按独立 EvidenceGroup 计算 IDCG / NDCG@K、All-Hop Recall@K、Full-Hop MRR@5、Evidence Coverage、FRR 与 OOD 拒答率
 * - 生成侧使用独立低温度裁判配置（temperature=0.0），计算原子声明忠实度、ALCE Citation P/R/F1 与 KeyPoint Recall
 */
@Service
@Log4j2
public class RagEvaluationService {

    public static final List<String> DEFAULT_MODES = List.of(
            "bm25", "naive", "hybrid", "rerank", "advanced_no_graph", "advanced");
    private static final Pattern JSON_BLOCK_PATTERN = Pattern.compile("\\{[\\s\\S]*\\}");
    private static final Pattern CITATION_INDEX_PATTERN = Pattern.compile("\\[(\\d+)]");
    private static final Pattern REFUSAL_PATTERN = Pattern.compile("(未找到相关|无法回答|没有足够信息|知识库中未|不在知识库)");
    private static final int MAX_ASYNC_JOBS = 30;
    private static final ExecutorService EVAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final Map<String, EvalJobStatus> evalJobs = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, EvalJobStatus> eldest) {
                    return size() > MAX_ASYNC_JOBS;
                }
            });

    private static final String JUDGE_SYSTEM_PROMPT = """
            你是一个客观严谨的 RAG 系统评测裁判。请先将【系统最终回答】拆解为独立可核验的原子事实声明（claims），再逐条核对是否被【检索到的参考上下文】直接支持，并输出严格合法的 JSON 对象（不要包含 Markdown 代码块或其他解释）：
            1. totalClaims (整数 >= 1)：回答中的核心事实声明总数（若为拒答回复记为 1）。
            2. supportedClaims (整数 0..totalClaims)：完全有参考上下文支撑（或严格执行未找到即拒答）的声明数。
            3. unsupportedClaims (字符串数组)：未被上下文支持或编造的声明简述，无则输出 []。
            4. faithfulness (1-5 整数)：回答忠实度综合评分；无编造或正确拒答给 5，轻微外推给 4，明显编造给 1-2。
            5. answerRelevance (1-5 整数)：回答是否切题解答用户问题（库外题正确拒答给 5）。
            6. refusalCorrect (布尔值)：answerable=false 时是否正确拒答；answerable=true 时是否有效解答而非误拒答。
            JSON 示例：
            {"totalClaims": 3, "supportedClaims": 3, "unsupportedClaims": [], "faithfulness": 5, "answerRelevance": 5, "refusalCorrect": true, "reason": "简短理由"}
            """;

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final HybridRagRetriever hybridRagRetriever;
    private final ObjectProvider<RagChatService> ragChatServiceProvider;
    private final ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;
    private final ObjectProvider<DashScopeRerankClient> rerankClientProvider;
    private final ObjectMapper objectMapper;
    private final String judgeModel;
    private final double judgeTemperature;

    public RagEvaluationService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectProvider<RagChatService> ragChatServiceProvider,
            ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
            ObjectMapper objectMapper) {
        this(vectorStoreProvider, hybridRagRetriever, ragChatServiceProvider, chatClientBuilderProvider,
                null, objectMapper, "", 0.0);
    }

    public RagEvaluationService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectProvider<RagChatService> ragChatServiceProvider,
            ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
            ObjectProvider<DashScopeRerankClient> rerankClientProvider,
            ObjectMapper objectMapper) {
        this(vectorStoreProvider, hybridRagRetriever, ragChatServiceProvider, chatClientBuilderProvider,
                rerankClientProvider, objectMapper, "", 0.0);
    }

    @Autowired
    public RagEvaluationService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectProvider<RagChatService> ragChatServiceProvider,
            ObjectProvider<ChatClient.Builder> chatClientBuilderProvider,
            ObjectProvider<DashScopeRerankClient> rerankClientProvider,
            ObjectMapper objectMapper,
            @Value("${rag.eval.judge.model:}") String judgeModel,
            @Value("${rag.eval.judge.temperature:0.0}") double judgeTemperature) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.hybridRagRetriever = hybridRagRetriever;
        this.ragChatServiceProvider = ragChatServiceProvider;
        this.chatClientBuilderProvider = chatClientBuilderProvider;
        this.rerankClientProvider = rerankClientProvider;
        this.objectMapper = objectMapper;
        this.judgeModel = judgeModel != null ? judgeModel.trim() : "";
        this.judgeTemperature = judgeTemperature;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvidenceGroup {
        private String groupId;
        private List<String> aliases;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvalCase {
        private String id;
        private String category;
        private String domain;
        private String question;
        private List<String> expectedSources;
        private List<EvidenceGroup> evidenceGroups;
        private List<String> expectedKeywords;
        private List<String> conversationHistory;
        private String referenceAnswer;
        private List<String> referenceKeyPoints;
        private boolean answerable = true;

        public EvalCase(
                String id,
                String category,
                String question,
                List<String> expectedSources,
                List<String> expectedKeywords,
                boolean answerable) {
            this.id = id;
            this.category = category;
            this.question = question;
            this.expectedSources = expectedSources;
            this.expectedKeywords = expectedKeywords;
            this.answerable = answerable;
        }
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class CaseEvalOutcome {
        private String id;
        private String category;
        private String domain;
        private String question;
        private boolean hitAt1;
        private boolean hitAt3;
        private boolean hitAt5;
        private boolean allHopHitAtK;
        private double reciprocalRank;
        private double fullHopReciprocalRank;
        private double recallAtK;
        private double evidenceCoverage;
        private double ndcg;
        private double contextPrecision;
        private double keywordCoverage;
        private boolean falseRefused;
        private boolean oodRejected;
        private long latencyMs;
        private String routeType;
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
        private int totalClaims;
        private int supportedClaims;
        private double claimFaithfulness;
        private double citationPrecision;
        private double citationRecall;
        private double citationF1;
        private double keyPointRecall;
        private List<String> unsupportedClaims;
        private String reason;
        private String answerPreview;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class GenerationSummary {
        private int sampledCases;
        private double avgFaithfulness;
        private double avgClaimFaithfulness;
        private double avgAnswerRelevance;
        private double avgCitationPrecision;
        private double avgCitationRecall;
        private double avgCitationF1;
        private double avgKeyPointRecall;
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
        private double falseRefusalRate;
        private double hitRateAt1;
        private double hitRateAt3;
        private double hitRateAt5;
        private double recallAt5;
        private double allHopRecallAt5;
        private double mrrAt5;
        private double fullHopMrrAt5;
        private double avgEvidenceCoverage;
        private double ndcgAt5;
        private double avgContextPrecision;
        private double avgKeywordCoverage;
        private double avgLatencyMs;
        private long p95LatencyMs;
        private Map<String, CategoryMetrics> categoryMetrics;
        private GenerationSummary generationMetrics;
        private List<CaseEvalOutcome> details;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class CategoryMetrics {
        private String category;
        private int totalCases;
        private int answerableCases;
        private int outOfDomainCases;
        private double hitRateAt1;
        private double hitRateAt5;
        private double allHopRecallAt5;
        private double mrrAt5;
        private double ndcgAt5;
        private double outOfDomainRejectionRate;
        private double avgLatencyMs;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class EvalJobStatus {
        private String jobId;
        private Long userId;
        private String status;
        private int completedModes;
        private int totalModes;
        private String currentMode;
        private String error;
        private LocalDateTime createdAt;
        private Map<String, Object> report;
    }

    public List<EvalCase> loadDefaultDataset() {
        return loadDataset("rag/eval-dataset.json");
    }

    public List<EvalCase> loadMultiturnDataset() {
        return loadDataset("rag/eval-dataset-multiturn.json");
    }

    private List<EvalCase> loadDataset(String path) {
        ClassPathResource resource = new ClassPathResource(path);
        if (!resource.exists()) {
            return List.of();
        }
        try (InputStream is = resource.getInputStream()) {
            return objectMapper.readValue(is, new TypeReference<List<EvalCase>>() {});
        } catch (Exception e) {
            log.warn("加载 RAG 评测数据集失败 ({}): {}", path, e.getMessage());
            return List.of();
        }
    }

    public Map<String, Object> evaluate(Long userId, List<String> requestedModes, List<EvalCase> customCases, int topK) {
        return evaluate(userId, requestedModes, customCases, topK, false, 12);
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
        int genLimit = generationSampleLimit > 0 ? generationSampleLimit : 12;

        Map<String, ModeMetrics> metricsByMode = new LinkedHashMap<>();
        for (String mode : modes) {
            metricsByMode.put(mode, evaluateSingleMode(
                    vectorStore, userId, mode, cases, k, includeGenerationEval, genLimit));
        }

        return Map.of(
                "topK", k,
                "caseCount", cases.size(),
                "includeGenerationEval", includeGenerationEval,
                "judgeModel", judgeModel.isEmpty() ? "default-chat-model" : judgeModel,
                "modes", modes,
                "results", metricsByMode);
    }

    public EvalJobStatus startAsyncEvaluation(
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
        int genLimit = generationSampleLimit > 0 ? generationSampleLimit : 12;

        String jobId = "eval-" + UUID.randomUUID().toString().substring(0, 8);
        EvalJobStatus status = EvalJobStatus.builder()
                .jobId(jobId)
                .userId(userId)
                .status("RUNNING")
                .completedModes(0)
                .totalModes(modes.size())
                .currentMode(modes.get(0))
                .createdAt(LocalDateTime.now())
                .build();
        evalJobs.put(jobId, status);

        CompletableFuture.runAsync(() -> {
            try {
                Map<String, ModeMetrics> metricsByMode = new LinkedHashMap<>();
                for (int i = 0; i < modes.size(); i++) {
                    String mode = modes.get(i);
                    status.setCurrentMode(mode);
                    metricsByMode.put(mode, evaluateSingleMode(
                            vectorStore, userId, mode, cases, k, includeGenerationEval, genLimit));
                    status.setCompletedModes(i + 1);
                }
                status.setReport(Map.of(
                        "topK", k,
                        "caseCount", cases.size(),
                        "includeGenerationEval", includeGenerationEval,
                        "judgeModel", judgeModel.isEmpty() ? "default-chat-model" : judgeModel,
                        "modes", modes,
                        "results", metricsByMode));
                status.setStatus("COMPLETED");
            } catch (Exception e) {
                log.error("异步 RAG 评测失败: jobId={}", jobId, e);
                status.setError(e.getMessage());
                status.setStatus("FAILED");
            }
        }, EVAL_EXECUTOR);

        return status;
    }

    public EvalJobStatus getEvaluationJob(String jobId, Long userId) {
        EvalJobStatus job = evalJobs.get(jobId);
        if (job == null) {
            return null;
        }
        if (userId != null && job.getUserId() != null && !job.getUserId().equals(userId)) {
            throw new SecurityException("无权查看其他用户的评测任务");
        }
        return job;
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
        int falseRefusals = 0;
        int hit1 = 0;
        int hit3 = 0;
        int hit5 = 0;
        int allHopHits = 0;
        double sumRr = 0.0;
        double sumFullHopRr = 0.0;
        double sumRecall = 0.0;
        double sumEvidenceCov = 0.0;
        double sumNdcg = 0.0;
        double sumContextPrec = 0.0;
        double sumKeywordCov = 0.0;

        Map<String, CategoryAccumulator> categoryAccumulators = new LinkedHashMap<>();

        for (EvalCase evalCase : cases) {
            List<String> history = evalCase.getConversationHistory() != null ? evalCase.getConversationHistory() : List.of();
            HybridRagRetriever.RetrievalResult result = hybridRagRetriever.retrieve(
                    vectorStore, evalCase.getQuestion(), userId, null, mode, history, topK, true);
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

            List<EvidenceGroup> groups = resolveEvidenceGroups(evalCase);
            double evCov = evalCase.isAnswerable() ? computeEvidenceCoverage(docs, groups, topK) : 0.0;
            boolean allHopHit = evalCase.isAnswerable() && evCov >= 1.0;
            int fullHopRank = evalCase.isAnswerable() ? findFullHopRank(docs, groups, topK) : 0;
            double fullHopRr = fullHopRank > 0 ? 1.0 / fullHopRank : 0.0;
            double recall = evalCase.isAnswerable() ? evCov : 0.0;
            double ndcg = evalCase.isAnswerable() ? computeNdcgAtK(docs, evalCase, topK) : 0.0;
            double ctxPrec = evalCase.isAnswerable() ? computeContextPrecision(docs, evalCase, topK) : 0.0;
            double kwCov = computeKeywordCoverage(docs, evalCase.getExpectedKeywords());
            boolean lowConf = docs.isEmpty() || isLowConfidence(docs, result.isRerankApplied());
            boolean rejected = !evalCase.isAnswerable() && lowConf;
            boolean falseRefused = evalCase.isAnswerable() && docs.isEmpty();

            if (evalCase.isAnswerable()) {
                answerableCount++;
                if (h1) hit1++;
                if (h3) hit3++;
                if (h5) hit5++;
                if (allHopHit) allHopHits++;
                if (falseRefused) falseRefusals++;
                sumRr += rr;
                sumFullHopRr += fullHopRr;
                sumRecall += recall;
                sumEvidenceCov += evCov;
                sumNdcg += ndcg;
                sumContextPrec += ctxPrec;
                sumKeywordCov += kwCov;
            } else {
                outOfDomainCount++;
                if (rejected) {
                    outOfDomainRejected++;
                }
            }

            String categoryKey = (evalCase.getCategory() != null && !evalCase.getCategory().isBlank())
                    ? evalCase.getCategory()
                    : "uncategorized";
            categoryAccumulators
                    .computeIfAbsent(categoryKey, k -> new CategoryAccumulator())
                    .record(evalCase.isAnswerable(), h1, h5, allHopHit, rr, ndcg, rejected, result.getLatencyMs());

            details.add(CaseEvalOutcome.builder()
                    .id(evalCase.getId())
                    .category(evalCase.getCategory())
                    .domain(evalCase.getDomain())
                    .question(evalCase.getQuestion())
                    .hitAt1(h1)
                    .hitAt3(h3)
                    .hitAt5(h5)
                    .allHopHitAtK(allHopHit)
                    .reciprocalRank(round4(rr))
                    .fullHopReciprocalRank(round4(fullHopRr))
                    .recallAtK(round4(recall))
                    .evidenceCoverage(round4(evCov))
                    .ndcg(round4(ndcg))
                    .contextPrecision(round4(ctxPrec))
                    .keywordCoverage(round4(kwCov))
                    .falseRefused(falseRefused)
                    .oodRejected(rejected)
                    .latencyMs(result.getLatencyMs())
                    .routeType(result.getRouteType())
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
        long p95 = latencies.isEmpty() ? 0L
                : latencies.get(Math.max(0, Math.min(latencies.size() - 1, (int) Math.ceil(latencies.size() * 0.95) - 1)));

        Map<String, CategoryMetrics> categoryMetricsMap = new LinkedHashMap<>();
        for (Map.Entry<String, CategoryAccumulator> entry : categoryAccumulators.entrySet()) {
            categoryMetricsMap.put(entry.getKey(), entry.getValue().toMetrics(entry.getKey(), this));
        }

        return ModeMetrics.builder()
                .mode(mode)
                .totalCases(cases.size())
                .answerableCases(answerableCount)
                .outOfDomainCases(outOfDomainCount)
                .outOfDomainRejected(outOfDomainRejected)
                .outOfDomainRejectionRate(oodRate)
                .falseRefusalRate(round4(falseRefusals / denom))
                .hitRateAt1(round4(hit1 / denom))
                .hitRateAt3(round4(hit3 / denom))
                .hitRateAt5(round4(hit5 / denom))
                .recallAt5(round4(sumRecall / denom))
                .allHopRecallAt5(round4(allHopHits / denom))
                .mrrAt5(round4(sumRr / denom))
                .fullHopMrrAt5(round4(sumFullHopRr / denom))
                .avgEvidenceCoverage(round4(sumEvidenceCov / denom))
                .ndcgAt5(round4(sumNdcg / denom))
                .avgContextPrecision(round4(sumContextPrec / denom))
                .avgKeywordCoverage(round4(sumKeywordCov / denom))
                .avgLatencyMs(Math.round(avgLatency * 10.0) / 10.0)
                .p95LatencyMs(p95)
                .categoryMetrics(categoryMetricsMap)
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
        double sumClaimFaith = 0.0;
        double sumCitP = 0.0;
        double sumCitR = 0.0;
        double sumCitF1 = 0.0;
        double sumKpRec = 0.0;
        int refusalHits = 0;

        for (int idx : sampleIndices) {
            EvalCase evalCase = cases.get(idx);
            HybridRagRetriever.RetrievalResult retrieval = results.get(idx);
            List<Document> docs = retrieval.getDocuments() != null ? retrieval.getDocuments() : List.of();
            List<RagCitationDTO> citations = retrieval.getCitations() != null ? retrieval.getCitations() : List.of();

            String answer = chatService.generateSingleTurnAnswer(evalCase.getQuestion(), docs, citations);
            StringBuilder contextBuilder = new StringBuilder();
            for (int i = 0; i < docs.size(); i++) {
                String sourceLabel = (i < citations.size()) ? citations.get(i).getSourceName() : "文档";
                String snippet = docs.get(i).getText() != null ? docs.get(i).getText() : "";
                String bounded = snippet.length() > 2000 ? snippet.substring(0, 2000) : snippet;
                contextBuilder.append("[").append(i + 1).append("] 来源：《").append(sourceLabel).append("》\n")
                        .append(bounded).append("\n\n");
            }
            String contextPreview = contextBuilder.isEmpty() ? "(空，未召回任何片段)" : contextBuilder.toString();

            String judgeInput = String.format(
                    "answerable=%s\n【用户问题】：%s\n\n【检索到的参考上下文】：\n%s\n\n【系统最终回答】：\n%s",
                    evalCase.isAnswerable(), evalCase.getQuestion(), contextPreview, answer);

            boolean isRefusalText = answer != null && REFUSAL_PATTERN.matcher(answer).find();
            boolean defaultRefOk = evalCase.isAnswerable() ? !isRefusalText : (docs.isEmpty() || isRefusalText);

            GenerationCaseOutcome parsed = GenerationCaseOutcome.builder()
                    .faithfulness(3).answerRelevance(3).totalClaims(1).supportedClaims(0)
                    .unsupportedClaims(List.of()).refusalCorrect(defaultRefOk).reason("解析裁判结果失败").build();

            try {
                ChatOptions.Builder opts = ChatOptions.builder().temperature(judgeTemperature);
                if (!judgeModel.isEmpty()) {
                    opts.model(judgeModel);
                }
                String rawJudge = judgeClient.prompt()
                        .options(opts.build())
                        .system(JUDGE_SYSTEM_PROMPT)
                        .user(judgeInput)
                        .call()
                        .content();
                parsed = parseJudgeResponse(rawJudge, evalCase, answer, defaultRefOk);
            } catch (Exception e) {
                log.warn("LLM 裁判打分失败: {}", e.getMessage());
            }

            double[] alce = computeAlceCitationMetrics(answer, citations, evalCase);
            double kpRecall = computeKeyPointRecall(answer, evalCase);
            double claimRatio = parsed.getTotalClaims() > 0
                    ? round4((double) parsed.getSupportedClaims() / parsed.getTotalClaims()) : 0.0;

            sumFaith += parsed.getFaithfulness();
            sumRel += parsed.getAnswerRelevance();
            sumClaimFaith += claimRatio;
            sumCitP += alce[0];
            sumCitR += alce[1];
            sumCitF1 += alce[2];
            sumKpRec += kpRecall;
            if (parsed.isRefusalCorrect()) {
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
                    .faithfulness(parsed.getFaithfulness())
                    .answerRelevance(parsed.getAnswerRelevance())
                    .refusalCorrect(parsed.isRefusalCorrect())
                    .totalClaims(parsed.getTotalClaims())
                    .supportedClaims(parsed.getSupportedClaims())
                    .claimFaithfulness(claimRatio)
                    .citationPrecision(round4(alce[0]))
                    .citationRecall(round4(alce[1]))
                    .citationF1(round4(alce[2]))
                    .keyPointRecall(round4(kpRecall))
                    .unsupportedClaims(parsed.getUnsupportedClaims())
                    .reason(parsed.getReason())
                    .answerPreview(preview)
                    .build());
        }

        double n = Math.max(1, outcomes.size());
        return GenerationSummary.builder()
                .sampledCases(outcomes.size())
                .avgFaithfulness(round4(sumFaith / n))
                .avgClaimFaithfulness(round4(sumClaimFaith / n))
                .avgAnswerRelevance(round4(sumRel / n))
                .avgCitationPrecision(round4(sumCitP / n))
                .avgCitationRecall(round4(sumCitR / n))
                .avgCitationF1(round4(sumCitF1 / n))
                .avgKeyPointRecall(round4(sumKpRec / n))
                .refusalAccuracy(round4(refusalHits / n))
                .samples(outcomes)
                .build();
    }

    double[] computeAlceCitationMetrics(String answer, List<RagCitationDTO> citations, EvalCase evalCase) {
        if (!evalCase.isAnswerable()) {
            boolean refused = answer == null || REFUSAL_PATTERN.matcher(answer).find();
            double v = refused ? 1.0 : 0.0;
            return new double[]{v, v, v};
        }
        if (answer == null || citations == null || citations.isEmpty()) {
            return new double[]{0.0, 0.0, 0.0};
        }
        Set<Integer> citedIndices = new HashSet<>();
        Matcher m = CITATION_INDEX_PATTERN.matcher(answer);
        while (m.find()) {
            int idx = Integer.parseInt(m.group(1));
            if (idx >= 1 && idx <= citations.size()) {
                citedIndices.add(idx);
            }
        }
        if (citedIndices.isEmpty()) {
            return new double[]{0.0, 0.0, 0.0};
        }
        List<EvidenceGroup> groups = resolveEvidenceGroups(evalCase);
        Set<String> coveredGroups = new HashSet<>();
        int relevantCited = 0;
        for (int idx : citedIndices) {
            String src = decodeSafely(String.valueOf(citations.get(idx - 1).getSourceName())).toLowerCase(Locale.ROOT);
            boolean matchedAny = false;
            for (EvidenceGroup g : groups) {
                if (matchesGroup(src, g)) {
                    coveredGroups.add(g.getGroupId());
                    matchedAny = true;
                }
            }
            if (matchedAny || groups.isEmpty()) {
                relevantCited++;
            }
        }
        double precision = (double) relevantCited / citedIndices.size();
        double recall = groups.isEmpty() ? 1.0 : (double) coveredGroups.size() / groups.size();
        double f1 = (precision + recall) > 0.0 ? 2.0 * precision * recall / (precision + recall) : 0.0;
        return new double[]{precision, recall, f1};
    }

    double computeKeyPointRecall(String answer, EvalCase evalCase) {
        List<String> points = (evalCase.getReferenceKeyPoints() != null && !evalCase.getReferenceKeyPoints().isEmpty())
                ? evalCase.getReferenceKeyPoints()
                : evalCase.getExpectedKeywords();
        if (points == null || points.isEmpty()) {
            return 1.0;
        }
        if (answer == null || answer.isBlank()) {
            return 0.0;
        }
        String lower = answer.toLowerCase(Locale.ROOT);
        long hit = points.stream().filter(p -> lower.contains(p.toLowerCase(Locale.ROOT))).count();
        return (double) hit / points.size();
    }

    GenerationCaseOutcome parseJudgeResponse(String rawJudge, EvalCase evalCase, String answer, boolean defaultRefOk) {
        int faith = 3;
        int rel = 3;
        int totalClaims = 1;
        int supportedClaims = 0;
        List<String> unsupportedClaims = new ArrayList<>();
        boolean refOk = defaultRefOk;
        String reason = "解析裁判结果失败";

        try {
            Matcher m = JSON_BLOCK_PATTERN.matcher(rawJudge != null ? rawJudge : "");
            if (m.find()) {
                JsonNode node = objectMapper.readTree(m.group());
                faith = Math.max(1, Math.min(5, node.path("faithfulness").asInt(3)));
                rel = Math.max(1, Math.min(5, node.path("answerRelevance").asInt(3)));
                totalClaims = Math.max(1, node.path("totalClaims").asInt(1));
                int defaultSupported = faith >= 4 ? totalClaims : Math.max(0, totalClaims - 1);
                supportedClaims = Math.max(0, Math.min(totalClaims, node.path("supportedClaims").asInt(defaultSupported)));
                if (node.has("unsupportedClaims") && node.get("unsupportedClaims").isArray()) {
                    for (JsonNode item : node.get("unsupportedClaims")) {
                        if (!item.asText("").isBlank()) {
                            unsupportedClaims.add(item.asText());
                        }
                    }
                }
                refOk = node.path("refusalCorrect").asBoolean(defaultRefOk);
                reason = node.path("reason").asText("");
            }
        } catch (Exception e) {
            log.debug("解析裁判 JSON 失败: {}", e.getMessage());
        }

        return GenerationCaseOutcome.builder()
                .id(evalCase != null ? evalCase.getId() : null)
                .category(evalCase != null ? evalCase.getCategory() : null)
                .question(evalCase != null ? evalCase.getQuestion() : null)
                .answerable(evalCase == null || evalCase.isAnswerable())
                .faithfulness(faith)
                .answerRelevance(rel)
                .refusalCorrect(refOk)
                .totalClaims(totalClaims)
                .supportedClaims(supportedClaims)
                .claimFaithfulness(round4((double) supportedClaims / totalClaims))
                .unsupportedClaims(unsupportedClaims)
                .reason(reason)
                .answerPreview(answer)
                .build();
    }

    private List<EvidenceGroup> resolveEvidenceGroups(EvalCase evalCase) {
        if (evalCase.getEvidenceGroups() != null && !evalCase.getEvidenceGroups().isEmpty()) {
            return evalCase.getEvidenceGroups();
        }
        List<String> sources = evalCase.getExpectedSources();
        if (sources == null || sources.isEmpty()) {
            return List.of();
        }
        // 旧数据集中的 expectedSources 多为同一文档的不同别名，按单证据组计算避免 IDCG 假倒挂
        return List.of(new EvidenceGroup("g0", sources));
    }

    private boolean matchesGroup(String lowerSource, EvidenceGroup group) {
        if (group == null || group.getAliases() == null || group.getAliases().isEmpty()) {
            return false;
        }
        return group.getAliases().stream().anyMatch(a -> lowerSource.contains(a.toLowerCase(Locale.ROOT)));
    }

    private double computeEvidenceCoverage(List<Document> docs, List<EvidenceGroup> groups, int topK) {
        if (groups.isEmpty()) {
            return 1.0;
        }
        if (docs == null || docs.isEmpty()) {
            return 0.0;
        }
        int k = Math.min(Math.max(1, topK), docs.size());
        Set<String> hitGroups = new HashSet<>();
        for (int i = 0; i < k; i++) {
            String src = decodeSafely(String.valueOf(docs.get(i).getMetadata().getOrDefault("source_filename", "")))
                    .toLowerCase(Locale.ROOT);
            for (EvidenceGroup g : groups) {
                if (matchesGroup(src, g)) {
                    hitGroups.add(g.getGroupId());
                }
            }
        }
        return (double) hitGroups.size() / groups.size();
    }

    private int findFullHopRank(List<Document> docs, List<EvidenceGroup> groups, int topK) {
        if (groups.isEmpty() || docs == null || docs.isEmpty()) {
            return 0;
        }
        int k = Math.min(Math.max(1, topK), docs.size());
        Set<String> hitGroups = new HashSet<>();
        for (int i = 0; i < k; i++) {
            String src = decodeSafely(String.valueOf(docs.get(i).getMetadata().getOrDefault("source_filename", "")))
                    .toLowerCase(Locale.ROOT);
            for (EvidenceGroup g : groups) {
                if (matchesGroup(src, g)) {
                    hitGroups.add(g.getGroupId());
                }
            }
            if (hitGroups.size() == groups.size()) {
                return i + 1;
            }
        }
        return 0;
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
        List<EvidenceGroup> groups = resolveEvidenceGroups(evalCase);
        List<String> expectedKeywords = evalCase.getExpectedKeywords() != null ? evalCase.getExpectedKeywords() : List.of();

        for (int i = 0; i < docs.size(); i++) {
            Document doc = docs.get(i);
            String source = decodeSafely(String.valueOf(doc.getMetadata().getOrDefault("source_filename", "")))
                    .toLowerCase(Locale.ROOT);
            String text = (doc.getText() != null ? doc.getText() : "").toLowerCase(Locale.ROOT);

            boolean sourceMatch = groups.isEmpty() || groups.stream().anyMatch(g -> matchesGroup(source, g));
            boolean keywordMatch = expectedKeywords.isEmpty() || expectedKeywords.stream()
                    .anyMatch(kw -> text.contains(kw.toLowerCase(Locale.ROOT)));

            if (sourceMatch && keywordMatch) {
                return i + 1;
            }
        }
        return 0;
    }

    double computeNdcgAtK(List<Document> docs, EvalCase evalCase, int topK) {
        if (docs == null || docs.isEmpty()) {
            return 0.0;
        }
        int k = Math.min(Math.max(1, topK), docs.size());
        List<EvidenceGroup> groups = resolveEvidenceGroups(evalCase);
        Set<String> rewardedGroups = new HashSet<>();
        double dcg = 0.0;
        for (int i = 0; i < k; i++) {
            double rel = gradedRelevance(docs.get(i), evalCase, groups);
            String src = decodeSafely(String.valueOf(docs.get(i).getMetadata().getOrDefault("source_filename", "")))
                    .toLowerCase(Locale.ROOT);
            String matchedGroup = groups.stream().filter(g -> matchesGroup(src, g)).map(EvidenceGroup::getGroupId).findFirst().orElse(null);
            if (rel == 2.0 && matchedGroup != null && !rewardedGroups.add(matchedGroup)) {
                rel = 0.5;
            }
            if (rel > 0) {
                dcg += (Math.pow(2.0, rel) - 1.0) / (Math.log(i + 2.0) / Math.log(2.0));
            }
        }
        int idealDocs = Math.min(Math.max(1, topK), Math.max(1, groups.size()));
        double idcg = 0.0;
        for (int i = 0; i < idealDocs; i++) {
            idcg += (Math.pow(2.0, 2.0) - 1.0) / (Math.log(i + 2.0) / Math.log(2.0));
        }
        return idcg > 0 ? Math.min(1.0, dcg / idcg) : 0.0;
    }

    double computeContextPrecision(List<Document> docs, EvalCase evalCase, int topK) {
        if (docs == null || docs.isEmpty()) {
            return 0.0;
        }
        int k = Math.min(Math.max(1, topK), docs.size());
        List<EvidenceGroup> groups = resolveEvidenceGroups(evalCase);
        int relevantSoFar = 0;
        double sumPrecision = 0.0;
        for (int i = 0; i < k; i++) {
            if (gradedRelevance(docs.get(i), evalCase, groups) >= 2.0) {
                relevantSoFar++;
                sumPrecision += (double) relevantSoFar / (i + 1);
            }
        }
        return relevantSoFar > 0 ? sumPrecision / relevantSoFar : 0.0;
    }

    private double gradedRelevance(Document doc, EvalCase evalCase, List<EvidenceGroup> groups) {
        List<String> expectedKeywords = evalCase.getExpectedKeywords() != null ? evalCase.getExpectedKeywords() : List.of();
        String source = decodeSafely(String.valueOf(doc.getMetadata().getOrDefault("source_filename", "")))
                .toLowerCase(Locale.ROOT);
        String text = (doc.getText() != null ? doc.getText() : "").toLowerCase(Locale.ROOT);

        boolean sourceMatch = groups.isEmpty() || groups.stream().anyMatch(g -> matchesGroup(source, g));
        long kwMatched = expectedKeywords.stream()
                .filter(kw -> text.contains(kw.toLowerCase(Locale.ROOT)))
                .count();
        boolean fullKeywordMatch = expectedKeywords.isEmpty() || kwMatched > 0;

        if (sourceMatch && fullKeywordMatch) {
            return 2.0;
        }
        if (sourceMatch || (!expectedKeywords.isEmpty() && kwMatched >= Math.max(1, expectedKeywords.size() / 2.0))) {
            return 1.0;
        }
        return 0.0;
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

    private static class CategoryAccumulator {
        private int totalCases;
        private int answerableCases;
        private int outOfDomainCases;
        private int outOfDomainRejected;
        private int hit1;
        private int hit5;
        private int allHopHit;
        private double sumRr;
        private double sumNdcg;
        private long sumLatencyMs;

        void record(boolean answerable, boolean h1, boolean h5, boolean allHop,
                    double rr, double ndcg, boolean rejected, long latencyMs) {
            totalCases++;
            sumLatencyMs += latencyMs;
            if (answerable) {
                answerableCases++;
                if (h1) hit1++;
                if (h5) hit5++;
                if (allHop) allHopHit++;
                sumRr += rr;
                sumNdcg += ndcg;
            } else {
                outOfDomainCases++;
                if (rejected) outOfDomainRejected++;
            }
        }

        CategoryMetrics toMetrics(String category, RagEvaluationService service) {
            double ansDenom = Math.max(1, answerableCases);
            double oodRate = outOfDomainCases > 0 ? service.round4((double) outOfDomainRejected / outOfDomainCases) : 1.0;
            double avgLat = totalCases > 0 ? Math.round(((double) sumLatencyMs / totalCases) * 10.0) / 10.0 : 0.0;
            return CategoryMetrics.builder()
                    .category(category)
                    .totalCases(totalCases)
                    .answerableCases(answerableCases)
                    .outOfDomainCases(outOfDomainCases)
                    .hitRateAt1(answerableCases > 0 ? service.round4(hit1 / ansDenom) : 0.0)
                    .hitRateAt5(answerableCases > 0 ? service.round4(hit5 / ansDenom) : 0.0)
                    .allHopRecallAt5(answerableCases > 0 ? service.round4(allHopHit / ansDenom) : 0.0)
                    .mrrAt5(answerableCases > 0 ? service.round4(sumRr / ansDenom) : 0.0)
                    .ndcgAt5(answerableCases > 0 ? service.round4(sumNdcg / ansDenom) : 0.0)
                    .outOfDomainRejectionRate(oodRate)
                    .avgLatencyMs(avgLat)
                    .build();
        }
    }
}

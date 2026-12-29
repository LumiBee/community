package com.lumibee.hive.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.RagParentChunk;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Advanced RAG 混合检索引擎：
 * 1. 支持 5 种检索策略：bm25 | naive | hybrid | rerank | advanced
 * 2. 并发多路召回：ES IK 中文分词 BM25 全文召回 + Dense Vector 语义向量召回
 * 3. 中文技术感知 Query Rewriting（支持多轮指代消解）与 RRF (k=60) 融合
 * 4. DashScope gte-rerank-v2 语义精排与低置信度阈值截断
 */
@Component
@Log4j2
public class HybridRagRetriever {

    private static final int RRF_K = 60;
    private static final double DEFAULT_SIMILARITY_THRESHOLD = 0.28;
    private static final int DEFAULT_TOP_K = 5;
    private static final int RERANK_POOL_SIZE = 18;
    private static final double MMR_LAMBDA = 0.78;
    private static final int MAX_HYDRATED_PARENT_CHARS = 1800;
    private static final int SHORT_PARENT_EXPAND_THRESHOLD = 900;
    private static final String DEFAULT_VECTOR_INDEX = "hivelumi_knowledge";
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[a-zA-Z0-9_+#.-]+|[\\u4e00-\\u9fa5]+");
    private static final Pattern SYMPTOM_CUE_PATTERN = Pattern.compile("(为什么|怎么|不显示|不马上|刷新|失败|失效|卡住|报错|慢|掉线)");
    private static final Pattern PROPER_TECH_IDENT_PATTERN = Pattern.compile(
            "(@[A-Za-z_][A-Za-z0-9_]*|\\b[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]+)+\\b|\\b(?:[A-Z]{2,}[0-9]*|Rust|PyTorch|Kubernetes|Pin|Unpin|ZigBee|RedisBloom)\\b)");

    private static final ExecutorService VIRTUAL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final ObjectProvider<QueryRewriter> queryRewriterProvider;
    private final ObjectProvider<DashScopeRerankClient> rerankClientProvider;
    private final ObjectProvider<QueryRouter> queryRouterProvider;
    private final ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider;
    private final ObjectProvider<RagRetrievalCacheService> retrievalCacheServiceProvider;
    private final ObjectProvider<KnowledgeGraphService> knowledgeGraphServiceProvider;
    private final ObjectProvider<RagObservabilityService> observabilityServiceProvider;
    private final String vectorIndexName;

    public HybridRagRetriever(ObjectProvider<QueryRewriter> queryRewriterProvider) {
        this(queryRewriterProvider, null, DEFAULT_VECTOR_INDEX, null, null, null, null, null);
    }

    public HybridRagRetriever(
            ObjectProvider<QueryRewriter> queryRewriterProvider,
            ObjectProvider<DashScopeRerankClient> rerankClientProvider,
            String vectorIndexName) {
        this(queryRewriterProvider, rerankClientProvider, vectorIndexName, null, null, null, null, null);
    }

    public HybridRagRetriever(
            ObjectProvider<QueryRewriter> queryRewriterProvider,
            ObjectProvider<DashScopeRerankClient> rerankClientProvider,
            String vectorIndexName,
            ObjectProvider<QueryRouter> queryRouterProvider,
            ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider,
            ObjectProvider<RagRetrievalCacheService> retrievalCacheServiceProvider) {
        this(queryRewriterProvider, rerankClientProvider, vectorIndexName,
                queryRouterProvider, parentChunkMapperProvider, retrievalCacheServiceProvider, null, null);
    }

    @Autowired
    public HybridRagRetriever(
            ObjectProvider<QueryRewriter> queryRewriterProvider,
            ObjectProvider<DashScopeRerankClient> rerankClientProvider,
            @Value("${spring.ai.vectorstore.elasticsearch.index-name:" + DEFAULT_VECTOR_INDEX + "}")
            String vectorIndexName,
            ObjectProvider<QueryRouter> queryRouterProvider,
            ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider,
            ObjectProvider<RagRetrievalCacheService> retrievalCacheServiceProvider,
            ObjectProvider<KnowledgeGraphService> knowledgeGraphServiceProvider,
            ObjectProvider<RagObservabilityService> observabilityServiceProvider) {
        this.queryRewriterProvider = queryRewriterProvider;
        this.rerankClientProvider = rerankClientProvider;
        this.queryRouterProvider = queryRouterProvider;
        this.parentChunkMapperProvider = parentChunkMapperProvider;
        this.retrievalCacheServiceProvider = retrievalCacheServiceProvider;
        this.knowledgeGraphServiceProvider = knowledgeGraphServiceProvider;
        this.observabilityServiceProvider = observabilityServiceProvider;
        this.vectorIndexName = (vectorIndexName == null || vectorIndexName.isBlank())
                ? DEFAULT_VECTOR_INDEX
                : vectorIndexName;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class RetrievalResult {
        private String originalQuery;
        private String rewrittenQuery;
        private String mode;
        private String routeType;
        private int vectorCandidateCount;
        private int bm25CandidateCount;
        private int parentExpandedCount;
        private boolean cacheHit;
        private boolean rerankApplied;
        private long latencyMs;
        private List<Document> documents;
        private List<RagCitationDTO> citations;
    }

    public RetrievalResult retrieve(
            VectorStore vectorStore,
            String question,
            Long userId,
            String fileName,
            boolean advancedMode,
            int topK) {
        return retrieve(vectorStore, question, userId, fileName, advancedMode ? "advanced" : "naive", List.of(), topK);
    }

    public RetrievalResult retrieve(
            VectorStore vectorStore,
            String question,
            Long userId,
            String fileName,
            String requestedMode,
            int topK) {
        return retrieve(vectorStore, question, userId, fileName, requestedMode, List.of(), topK);
    }

    public RetrievalResult retrieve(
            VectorStore vectorStore,
            String question,
            Long userId,
            String fileName,
            String requestedMode,
            List<String> recentHistory,
            int topK) {
        return retrieve(vectorStore, question, userId, fileName, requestedMode, recentHistory, topK, false);
    }

    public RetrievalResult retrieve(
            VectorStore vectorStore,
            String question,
            Long userId,
            String fileName,
            String requestedMode,
            List<String> recentHistory,
            int topK,
            boolean bypassCache) {
        return retrieve(vectorStore, question, userId, fileName, requestedMode, recentHistory, topK, bypassCache, false);
    }

    public RetrievalResult retrieve(
            VectorStore vectorStore,
            String question,
            Long userId,
            String fileName,
            String requestedMode,
            List<String> recentHistory,
            int topK,
            boolean bypassCache,
            boolean includeCommunity) {

        long startNanos = System.nanoTime();
        int finalTopK = topK > 0 ? topK : DEFAULT_TOP_K;
        String mode = normalizeMode(requestedMode);
        boolean hasHistory = recentHistory != null && !recentHistory.isEmpty();

        RagRetrievalCacheService cacheService = (!bypassCache && !hasHistory && retrievalCacheServiceProvider != null)
                ? retrievalCacheServiceProvider.getIfAvailable()
                : null;
        if (cacheService != null) {
            RetrievalResult cached = cacheService.get(
                    userId, fileName, mode, question, finalTopK, includeCommunity, startNanos);
            if (cached != null) {
                recordObservability(cached);
                return cached;
            }
        }

        Filter.Expression filterExpression = buildFilterExpression(userId, fileName, includeCommunity);

        if ("naive".equals(mode)) {
            SearchRequest.Builder builder = SearchRequest.builder()
                    .query(question)
                    .topK(finalTopK);
            if (filterExpression != null) {
                builder.filterExpression(filterExpression);
            }
            List<Document> naiveDocs = safeSearch(vectorStore, builder.build());
            RetrievalResult result = RetrievalResult.builder()
                    .originalQuery(question)
                    .rewrittenQuery(question)
                    .mode(mode)
                    .routeType("DIRECT")
                    .vectorCandidateCount(naiveDocs.size())
                    .bm25CandidateCount(0)
                    .parentExpandedCount(0)
                    .cacheHit(false)
                    .rerankApplied(false)
                    .latencyMs(elapsedMs(startNanos))
                    .documents(naiveDocs)
                    .citations(buildCitations(naiveDocs, null, null))
                    .build();
            return finishRetrieval(result, cacheService, userId, fileName, mode, question, finalTopK, includeCommunity);
        }

        if ("bm25".equals(mode)) {
            List<Document> bm25Docs = searchEsBm25(vectorStore, question, finalTopK, userId, fileName, includeCommunity);
            RetrievalResult result = RetrievalResult.builder()
                    .originalQuery(question)
                    .rewrittenQuery(question)
                    .mode(mode)
                    .routeType("DIRECT")
                    .vectorCandidateCount(0)
                    .bm25CandidateCount(bm25Docs.size())
                    .parentExpandedCount(0)
                    .cacheHit(false)
                    .rerankApplied(false)
                    .latencyMs(elapsedMs(startNanos))
                    .documents(bm25Docs)
                    .citations(buildCitations(bm25Docs, null, null))
                    .build();
            return finishRetrieval(result, cacheService, userId, fileName, mode, question, finalTopK, includeCommunity);
        }

        boolean isAdvancedFamily = "advanced".equals(mode) || "advanced_no_graph".equals(mode);
        QueryRouter router = queryRouterProvider != null ? queryRouterProvider.getIfAvailable() : null;
        if (router == null) {
            router = new QueryRouter();
        }
        QueryRouter.RouteType routeType = resolveRouteType(mode, router, question, fileName, recentHistory);
        if (isAdvancedFamily && routeType == QueryRouter.RouteType.GLOBAL_SUMMARY) {
            List<Document> globalDocs = retrieveGlobalSummaryParents(userId, fileName, Math.max(finalTopK, 8), includeCommunity);
            if (!globalDocs.isEmpty()) {
                List<RagCitationDTO> globalCitations = buildCitations(globalDocs, null, null);
                RetrievalResult globalResult = RetrievalResult.builder()
                        .originalQuery(question)
                        .rewrittenQuery(question)
                        .mode(mode)
                        .routeType(routeType.name())
                        .vectorCandidateCount(0)
                        .bm25CandidateCount(0)
                        .parentExpandedCount(globalDocs.size())
                        .cacheHit(false)
                        .rerankApplied(false)
                        .latencyMs(elapsedMs(startNanos))
                        .documents(globalDocs)
                        .citations(globalCitations)
                        .build();
                return finishRetrieval(globalResult, cacheService, userId, fileName, mode, question, finalTopK, includeCommunity);
            }
            routeType = QueryRouter.RouteType.SEMANTIC_COMPLEX;
        }

        // 单轮无历史指代问题不再阻塞等待前置 LLM 改写；仅在多轮追问消解指代时前置调用 QueryRewriter
        boolean useContextualRewrite = isAdvancedFamily && hasHistory;
        boolean useRerank = isAdvancedFamily || "rerank".equals(mode);
        String rewrittenQuery = useContextualRewrite ? rewriteSafely(question, recentHistory) : question;

        int candidateK = Math.max(finalTopK * 5, 25);
        String primaryVectorQuery = useContextualRewrite ? rewrittenQuery : question;
        boolean runSecondary = useContextualRewrite && !rewrittenQuery.equalsIgnoreCase(question.trim());
        String bm25Query = runSecondary ? question + " " + rewrittenQuery : question;

        CompletableFuture<List<Document>> primaryFuture = CompletableFuture.supplyAsync(
                () -> safeSearch(vectorStore,
                        buildSearchRequest(primaryVectorQuery, candidateK, DEFAULT_SIMILARITY_THRESHOLD, filterExpression)),
                VIRTUAL_EXECUTOR);

        CompletableFuture<List<Document>> secondaryFuture = runSecondary
                ? CompletableFuture.supplyAsync(
                        () -> safeSearch(vectorStore,
                                buildSearchRequest(question, candidateK, DEFAULT_SIMILARITY_THRESHOLD, filterExpression)),
                        VIRTUAL_EXECUTOR)
                : CompletableFuture.completedFuture(List.of());

        CompletableFuture<List<Document>> bm25Future = CompletableFuture.supplyAsync(
                () -> searchEsBm25(vectorStore, bm25Query, candidateK, userId, fileName, includeCommunity),
                VIRTUAL_EXECUTOR);

        List<String> subQueries = (isAdvancedFamily && routeType == QueryRouter.RouteType.MULTI_HOP)
                ? router.decomposeMultiHop(question)
                : List.of();
        List<CompletableFuture<List<Document>>> subQueryFutures = new ArrayList<>();
        for (String subQ : subQueries) {
            subQueryFutures.add(CompletableFuture.supplyAsync(
                    () -> safeSearch(vectorStore, buildSearchRequest(subQ, Math.max(finalTopK * 2, 10), DEFAULT_SIMILARITY_THRESHOLD, filterExpression)),
                    VIRTUAL_EXECUTOR));
            subQueryFutures.add(CompletableFuture.supplyAsync(
                    () -> searchEsBm25(vectorStore, subQ, Math.max(finalTopK * 2, 10), userId, fileName, includeCommunity),
                    VIRTUAL_EXECUTOR));
        }

        KnowledgeGraphService graphService = ("advanced".equals(mode) && knowledgeGraphServiceProvider != null)
                ? knowledgeGraphServiceProvider.getIfAvailable()
                : null;
        CompletableFuture<List<Document>> graphFuture = graphService != null
                ? CompletableFuture.supplyAsync(
                        () -> graphService.expandMultiHopContext(userId, primaryVectorQuery, fileName, Math.max(finalTopK, 6), includeCommunity),
                        VIRTUAL_EXECUTOR)
                : CompletableFuture.completedFuture(List.of());

        List<Document> primaryCandidates = primaryFuture.join();
        List<Document> secondaryCandidates = secondaryFuture.join();
        List<Document> bm25Candidates = bm25Future.join();
        List<Document> graphCandidates = graphFuture.join();

        boolean singleDocScoped = fileName != null && !fileName.isBlank();
        if (singleDocScoped && primaryCandidates.isEmpty() && secondaryCandidates.isEmpty()
                && bm25Candidates.isEmpty() && graphCandidates.isEmpty()) {
            primaryCandidates = safeSearch(
                    vectorStore,
                    buildSearchRequest(primaryVectorQuery, candidateK, 0.0, filterExpression));
        }

        Map<String, Document> docByKey = new LinkedHashMap<>();
        Map<String, Integer> primaryRank = new HashMap<>();
        Map<String, Integer> secondaryRank = new HashMap<>();
        Map<String, Integer> bm25Rank = new HashMap<>();
        Map<String, Integer> graphRank = new HashMap<>();
        List<Map<String, Integer>> subRanks = new ArrayList<>();

        registerRankedCandidates(docByKey, primaryRank, primaryCandidates);
        registerRankedCandidates(docByKey, secondaryRank, secondaryCandidates);
        registerRankedCandidates(docByKey, bm25Rank, bm25Candidates);
        registerRankedCandidates(docByKey, graphRank, graphCandidates);
        for (CompletableFuture<List<Document>> subFuture : subQueryFutures) {
            List<Document> subDocs = subFuture.join();
            if (!subDocs.isEmpty()) {
                Map<String, Integer> subRankMap = new HashMap<>();
                registerRankedCandidates(docByKey, subRankMap, subDocs);
                subRanks.add(subRankMap);
            }
        }

        if (docByKey.isEmpty()) {
            RetrievalResult emptyResult = RetrievalResult.builder()
                    .originalQuery(question)
                    .rewrittenQuery(rewrittenQuery)
                    .mode(mode)
                    .routeType(routeType.name())
                    .vectorCandidateCount(0)
                    .bm25CandidateCount(0)
                    .parentExpandedCount(0)
                    .cacheHit(false)
                    .rerankApplied(false)
                    .latencyMs(elapsedMs(startNanos))
                    .documents(List.of())
                    .citations(List.of())
                    .build();
            return finishRetrieval(emptyResult, cacheService, userId, fileName, mode, question, finalTopK, includeCommunity);
        }

        double bm25Weight = (routeType == QueryRouter.RouteType.EXACT_TERM) ? 1.15 : 0.95;
        Map<String, Double> rrfScoreMap = computeRrfScores(
                docByKey,
                primaryRank,
                secondaryRank,
                bm25Rank,
                graphRank,
                subRanks,
                bm25Query,
                bm25Weight);

        int rrfLimit = useRerank ? Math.max(finalTopK * 2, RERANK_POOL_SIZE) : Math.max(finalTopK * 2, 10);
        final Map<String, Double> initialRrfScores = rrfScoreMap;
        List<Document> fusedDocs = docByKey.entrySet().stream()
                .sorted((a, b) -> Double.compare(
                        initialRrfScores.getOrDefault(b.getKey(), 0.0),
                        initialRrfScores.getOrDefault(a.getKey(), 0.0)))
                .limit(rrfLimit)
                .map(Map.Entry::getValue)
                .toList();

        boolean rerankApplied = false;
        Map<String, Double> rerankScoreMap = null;
        List<Document> rankedDocs = fusedDocs;
        DashScopeRerankClient reranker = (useRerank && rerankClientProvider != null)
                ? rerankClientProvider.getIfAvailable()
                : null;

        if (reranker != null && reranker.isAvailable()) {
            String rerankQuery = (hasHistory && useContextualRewrite && !rewrittenQuery.isBlank()) ? rewrittenQuery : question;
            int rerankTake = Math.min(fusedDocs.size(), Math.max(finalTopK * 2, 10));
            DashScopeRerankClient.RerankOutcome outcome = reranker.rerank(
                    rerankQuery, fusedDocs, rerankTake, !singleDocScoped);
            if (outcome.isApplied()) {
                rerankApplied = true;
                rerankScoreMap = outcome.getScoreByDocKey();
                rankedDocs = outcome.getDocuments();
            }
        }

        // Adaptive CRAG 补偿：仅针对无专有术语的口语症状描述，且首轮精排无有效高置信结果时，触发症状->机理扩展回退检索
        if (isAdvancedFamily && !hasHistory && !singleDocScoped
                && reranker != null && reranker.isAvailable()
                && needsSymptomFallback(rankedDocs, rerankScoreMap)
                && isColloquialSymptomQuery(question)) {
            String symptomExpanded = expandSymptomSafely(question);
            if (symptomExpanded != null && !symptomExpanded.isBlank()
                    && !symptomExpanded.equalsIgnoreCase(question.trim())) {
                rewrittenQuery = symptomExpanded;
                List<Document> fbVec = safeSearch(vectorStore,
                        buildSearchRequest(symptomExpanded, candidateK, DEFAULT_SIMILARITY_THRESHOLD, filterExpression));
                List<Document> fbBm25 = searchEsBm25(
                        vectorStore, symptomExpanded, candidateK, userId, fileName, includeCommunity);
                if (!fbVec.isEmpty() || !fbBm25.isEmpty()) {
                    Map<String, Integer> fbVecRank = new HashMap<>();
                    Map<String, Integer> fbBm25Rank = new HashMap<>();
                    registerRankedCandidates(docByKey, fbVecRank, fbVec);
                    registerRankedCandidates(docByKey, fbBm25Rank, fbBm25);
                    if (!fbVecRank.isEmpty()) subRanks.add(fbVecRank);
                    if (!fbBm25Rank.isEmpty()) subRanks.add(fbBm25Rank);
                    final Map<String, Double> expandedRrfScores = computeRrfScores(
                            docByKey, primaryRank, secondaryRank, bm25Rank, graphRank,
                            subRanks, symptomExpanded, bm25Weight);
                    rrfScoreMap = expandedRrfScores;
                    List<Document> expandedPool = docByKey.entrySet().stream()
                            .sorted((a, b) -> Double.compare(
                                    expandedRrfScores.getOrDefault(b.getKey(), 0.0),
                                    expandedRrfScores.getOrDefault(a.getKey(), 0.0)))
                            .limit(rrfLimit)
                            .map(Map.Entry::getValue)
                            .toList();
                    DashScopeRerankClient.RerankOutcome fbOutcome = reranker.rerank(
                            symptomExpanded, expandedPool, Math.min(expandedPool.size(), Math.max(finalTopK * 2, 10)), true);
                    if (fbOutcome.isApplied()) {
                        rerankApplied = true;
                        rerankScoreMap = fbOutcome.getScoreByDocKey();
                        rankedDocs = fbOutcome.getDocuments();
                    }
                }
            }
        }

        if (rerankApplied && rankedDocs != null && !rankedDocs.isEmpty()) {
            rankedDocs = calibrateWithRrfAndSourceSpecificity(
                    rankedDocs, rrfScoreMap, rerankScoreMap, rewrittenQuery,
                    reranker != null ? reranker.getMinScore() : 0.13, !singleDocScoped);
        }

        double sourcePenalty = 0.0;
        if (isAdvancedFamily && !singleDocScoped) {
            sourcePenalty = (routeType == QueryRouter.RouteType.MULTI_HOP) ? 0.22 : 0.06;
        }
        Map<String, Double> mmrOverrideScores = rerankApplied ? null : rrfScoreMap;
        List<Document> diverseDocs = applyMmrDeduplication(
                rankedDocs, finalTopK, MMR_LAMBDA, isAdvancedFamily && !singleDocScoped, sourcePenalty, mmrOverrideScores);
        List<RagCitationDTO> childCitations = buildCitations(diverseDocs, rrfScoreMap, rerankScoreMap);
        ParentHydrationOutcome hydrated = hydrateParentChunks(diverseDocs, childCitations);

        Set<String> vectorKeys = new HashSet<>(primaryRank.keySet());
        vectorKeys.addAll(secondaryRank.keySet());
        int vectorCount = vectorKeys.size();
        RetrievalResult finalResult = RetrievalResult.builder()
                .originalQuery(question)
                .rewrittenQuery(rewrittenQuery)
                .mode(mode)
                .routeType(routeType.name())
                .vectorCandidateCount(vectorCount)
                .bm25CandidateCount(bm25Candidates.size())
                .parentExpandedCount(hydrated.expandedCount())
                .cacheHit(false)
                .rerankApplied(rerankApplied)
                .latencyMs(elapsedMs(startNanos))
                .documents(hydrated.documents())
                .citations(hydrated.citations())
                .build();
        return finishRetrieval(finalResult, cacheService, userId, fileName, mode, question, finalTopK, includeCommunity);
    }

    private RetrievalResult finishRetrieval(
            RetrievalResult result,
            RagRetrievalCacheService cacheService,
            Long userId,
            String fileName,
            String mode,
            String question,
            int finalTopK,
            boolean includeCommunity) {
        if (cacheService != null) {
            cacheService.put(userId, fileName, mode, question, finalTopK, includeCommunity, result);
        }
        recordObservability(result);
        return result;
    }

    private void recordObservability(RetrievalResult result) {
        RagObservabilityService obs = observabilityServiceProvider != null
                ? observabilityServiceProvider.getIfAvailable()
                : null;
        if (obs != null) {
            obs.recordRetrieval(result);
        }
    }

    public List<Document> fuseWithRrf(
            Map<String, Document> docByKey,
            Map<String, Integer> primaryVectorRank,
            Map<String, Integer> secondaryVectorRank,
            String queryText,
            int topK) {
        return fuseWithRrf(docByKey, primaryVectorRank, secondaryVectorRank, Map.of(), queryText, topK);
    }

    public List<Document> fuseWithRrf(
            Map<String, Document> docByKey,
            Map<String, Integer> primaryVectorRank,
            Map<String, Integer> secondaryVectorRank,
            Map<String, Integer> bm25Rank,
            String queryText,
            int topK) {

        Map<String, Double> rrfScores = computeRrfScores(
                docByKey, primaryVectorRank, secondaryVectorRank, bm25Rank, Map.of(), List.of(), queryText, 0.95);

        return docByKey.entrySet().stream()
                .sorted((a, b) -> Double.compare(
                        rrfScores.getOrDefault(b.getKey(), 0.0),
                        rrfScores.getOrDefault(a.getKey(), 0.0)))
                .limit(topK)
                .map(Map.Entry::getValue)
                .toList();
    }

    private Map<String, Double> computeRrfScores(
            Map<String, Document> docByKey,
            Map<String, Integer> primaryVectorRank,
            Map<String, Integer> secondaryVectorRank,
            Map<String, Integer> bm25Rank,
            Map<String, Integer> graphRank,
            List<Map<String, Integer>> subQueryRanks,
            String queryText,
            double bm25Weight) {

        Set<String> queryTerms = extractTerms(queryText);
        Map<String, Double> lexicalScoreByKey = new HashMap<>();
        for (Map.Entry<String, Document> entry : docByKey.entrySet()) {
            lexicalScoreByKey.put(entry.getKey(), computeLexicalScore(entry.getValue().getText(), queryTerms));
        }

        List<String> lexicalRankedKeys = new ArrayList<>(docByKey.keySet());
        lexicalRankedKeys.sort(Comparator.comparingDouble(
                (String key) -> lexicalScoreByKey.getOrDefault(key, 0.0)).reversed());

        Map<String, Integer> lexicalRank = new HashMap<>();
        int lexRank = 1;
        for (String key : lexicalRankedKeys) {
            if (lexicalScoreByKey.getOrDefault(key, 0.0) > 0.0) {
                lexicalRank.put(key, lexRank++);
            }
        }

        boolean hasEsBm25 = bm25Rank != null && !bm25Rank.isEmpty();
        double lexicalWeight = hasEsBm25 ? 0.35 : 0.90;

        Map<String, Double> rrfScores = new HashMap<>();
        for (String key : docByKey.keySet()) {
            double score = 0.0;
            Integer pRank = primaryVectorRank != null ? primaryVectorRank.get(key) : null;
            if (pRank != null) {
                score += 1.0 / (RRF_K + pRank);
            }
            Integer sRank = secondaryVectorRank != null ? secondaryVectorRank.get(key) : null;
            if (sRank != null) {
                score += 0.85 / (RRF_K + sRank);
            }
            Integer bRank = bm25Rank != null ? bm25Rank.get(key) : null;
            if (bRank != null) {
                score += bm25Weight / (RRF_K + bRank);
            }
            Integer gRank = graphRank != null ? graphRank.get(key) : null;
            if (gRank != null) {
                score += 0.55 / (RRF_K + gRank);
            }
            if (subQueryRanks != null) {
                for (Map<String, Integer> subMap : subQueryRanks) {
                    Integer subRank = subMap != null ? subMap.get(key) : null;
                    if (subRank != null) {
                        score += 0.75 / (RRF_K + subRank);
                    }
                }
            }
            Integer lRank = lexicalRank.get(key);
            if (lRank != null) {
                score += lexicalWeight / (RRF_K + lRank);
            }
            rrfScores.put(key, score);
        }
        return rrfScores;
    }

    @SuppressWarnings("rawtypes")
    private List<Document> searchEsBm25(
            VectorStore vectorStore,
            String queryText,
            int limit,
            Long userId,
            String fileName,
            boolean includeCommunity) {
        if (vectorStore == null || queryText == null || queryText.isBlank()) {
            return List.of();
        }
        Optional<ElasticsearchClient> clientOpt;
        try {
            clientOpt = vectorStore.getNativeClient();
        } catch (Exception e) {
            return List.of();
        }
        if (clientOpt.isEmpty()) {
            return List.of();
        }

        ElasticsearchClient esClient = clientOpt.get();
        List<Query> filters = new ArrayList<>();
        if (userId != null) {
            if (includeCommunity) {
                filters.add(Query.of(q -> q.bool(b -> b
                        .should(s -> s.term(t -> t.field("metadata.user_id.keyword").value(String.valueOf(userId))))
                        .should(s -> s.term(t -> t.field("metadata.doc_type.keyword").value("article")))
                        .minimumShouldMatch("1"))));
            } else {
                filters.add(Query.of(q -> q.term(t -> t
                        .field("metadata.user_id.keyword")
                        .value(String.valueOf(userId)))));
            }
        }
        if (fileName != null && !fileName.isBlank()) {
            filters.add(Query.of(q -> q.term(t -> t
                    .field("metadata.source_filename.keyword")
                    .value(fileName))));
        }

        try {
            SearchResponse<Map> response = esClient.search(s -> s
                    .index(vectorIndexName)
                    .size(limit)
                    .source(src -> src.filter(f -> f.excludes("embedding")))
                    .query(q -> q.bool(b -> {
                        b.must(m -> m.multiMatch(mm -> mm
                                .query(queryText)
                                .fields(
                                        "content.ik^2.5",
                                        "content^1.0",
                                        "metadata.source_filename^1.3",
                                        "metadata.section_title^1.2")));
                        if (!filters.isEmpty()) {
                            b.filter(filters);
                        }
                        return b;
                    })),
                    Map.class);

            List<Document> docs = new ArrayList<>();
            for (Hit<Map> hit : response.hits().hits()) {
                Map source = hit.source();
                if (source == null) {
                    continue;
                }
                Object contentObj = source.get("content");
                String text = contentObj != null ? String.valueOf(contentObj) : "";
                if (text.isBlank() || !passesBm25RelevanceGate(text, queryText)) {
                    continue;
                }
                String docId = source.get("id") != null ? String.valueOf(source.get("id")) : hit.id();
                Map<String, Object> metadata = new HashMap<>();
                Object rawMeta = source.get("metadata");
                if (rawMeta instanceof Map<?, ?> rawMap) {
                    for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                        if (entry.getKey() != null && entry.getValue() != null) {
                            metadata.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                    }
                }
                docs.add(Document.builder()
                        .id(docId)
                        .text(text)
                        .metadata(metadata)
                        .score(hit.score())
                        .build());
            }
            return docs;
        } catch (Exception e) {
            log.warn("Elasticsearch BM25 全文检索失败，将仅使用向量/词法召回: {}", e.getMessage());
            return List.of();
        }
    }

    public boolean passesBm25RelevanceGate(String text, String queryText) {
        if (text == null || text.isBlank() || queryText == null || queryText.isBlank()) {
            return false;
        }
        Set<String> terms = extractTerms(queryText);
        if (terms.isEmpty()) {
            return true;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        int engCount = 0;
        int engMatched = 0;
        int totalMatched = 0;

        for (String term : terms) {
            boolean isEng = Character.isLetterOrDigit(term.charAt(0)) && term.charAt(0) < 128;
            if (isEng) {
                engCount++;
            }
            if (lower.contains(term)) {
                totalMatched++;
                if (isEng) {
                    engMatched++;
                }
            }
        }

        double coverage = (double) totalMatched / terms.size();
        if (engCount > 0) {
            return engMatched >= 1 || coverage >= 0.25;
        }
        return totalMatched >= Math.min(2, terms.size()) && coverage >= 0.18;
    }

    private void registerRankedCandidates(
            Map<String, Document> docByKey,
            Map<String, Integer> rankMap,
            List<Document> candidates) {
        int rank = 1;
        for (Document doc : candidates) {
            String key = documentKey(doc);
            docByKey.putIfAbsent(key, doc);
            rankMap.putIfAbsent(key, rank++);
        }
    }

    private String normalizeMode(String requestedMode) {
        if (requestedMode == null || requestedMode.isBlank()) {
            return "advanced";
        }
        String normalized = requestedMode.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "naive", "bm25", "hybrid", "rerank", "advanced", "advanced_no_graph" -> normalized;
            default -> "advanced";
        };
    }

    private long elapsedMs(long startNanos) {
        return Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    public double computeLexicalScore(String text, Set<String> queryTerms) {
        if (text == null || text.isBlank() || queryTerms == null || queryTerms.isEmpty()) {
            return 0.0;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        double score = 0.0;
        int matchedTerms = 0;

        for (String term : queryTerms) {
            if (term.isBlank()) {
                continue;
            }
            int tf = countOccurrences(lower, term);
            if (tf > 0) {
                matchedTerms++;
                double termWeight = term.length() >= 2 ? 1.5 : 0.6;
                score += termWeight * ((double) tf / (tf + 1.2));
            }
        }

        double coverageBonus = (double) matchedTerms / queryTerms.size();
        return score + coverageBonus;
    }

    public Set<String> extractTerms(String text) {
        Set<String> terms = new HashSet<>();
        if (text == null || text.isBlank()) {
            return terms;
        }
        Matcher matcher = TOKEN_PATTERN.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String token = matcher.group();
            if (token.matches("[\\u4e00-\\u9fa5]+")) {
                if (token.length() == 1) {
                    terms.add(token);
                } else {
                    for (int i = 0; i < token.length() - 1; i++) {
                        terms.add(token.substring(i, i + 2));
                    }
                }
            } else if (token.length() >= 2) {
                terms.add(token);
            }
        }
        return terms;
    }

    private int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
            if (count >= 10) {
                break;
            }
        }
        return count;
    }

    private String rewriteSafely(String question, List<String> recentHistory) {
        try {
            QueryRewriter rewriter = queryRewriterProvider != null ? queryRewriterProvider.getIfAvailable() : null;
            if (rewriter == null) {
                return question;
            }
            String rewritten = (recentHistory != null && !recentHistory.isEmpty())
                    ? rewriter.rewriteQueryWithHistory(question, recentHistory)
                    : rewriter.rewriteQuery(question);
            if (rewritten != null && !rewritten.isBlank() && rewritten.length() <= 300) {
                return rewritten.trim();
            }
        } catch (Exception e) {
            log.warn("QueryRewriter 执行失败，降级使用原始问题: {}", e.getMessage());
        }
        return question;
    }

    private SearchRequest buildSearchRequest(
            String query, int topK, double threshold, Filter.Expression filterExpression) {
        SearchRequest.Builder builder = SearchRequest.builder()
                .query(query)
                .topK(topK)
                .similarityThreshold(threshold);
        if (filterExpression != null) {
            builder.filterExpression(filterExpression);
        }
        return builder.build();
    }

    private String expandSymptomSafely(String question) {
        try {
            QueryRewriter rewriter = queryRewriterProvider != null ? queryRewriterProvider.getIfAvailable() : null;
            if (rewriter == null) {
                return question;
            }
            String expanded = rewriter.expandSymptomQuery(question);
            if (expanded != null && !expanded.isBlank() && expanded.length() <= 180) {
                return expanded.trim();
            }
        } catch (Exception e) {
            log.warn("症状扩展查询失败，沿用原始问句: {}", e.getMessage());
        }
        return question;
    }

    boolean isColloquialSymptomQuery(String question) {
        if (question == null || question.isBlank() || !SYMPTOM_CUE_PATTERN.matcher(question).find()) {
            return false;
        }
        int identCount = 0;
        Matcher pm = PROPER_TECH_IDENT_PATTERN.matcher(question);
        while (pm.find()) {
            identCount++;
        }
        return identCount < 2;
    }

    private boolean needsSymptomFallback(List<Document> rankedDocs, Map<String, Double> rerankScoreMap) {
        if (rankedDocs == null || rankedDocs.isEmpty()) {
            return true;
        }
        double topScore = rankedDocs.get(0).getScore() != null ? rankedDocs.get(0).getScore() : 0.0;
        if (rerankScoreMap != null && !rerankScoreMap.isEmpty()) {
            Double mapped = rerankScoreMap.get(documentKey(rankedDocs.get(0)));
            if (mapped != null) {
                topScore = mapped;
            }
        }
        return topScore < 0.22;
    }

    /**
     * 结合 Cross-Encoder 相关性得分、归一化 RRF 融合得分与源文档标题专一度，
     * 避免大杂烩综述文档（切片数 >= 30 且标题与问题无关）仅凭个别词频抢占专著文档的首位。
     */
    private List<Document> calibrateWithRrfAndSourceSpecificity(
            List<Document> rerankedDocs,
            Map<String, Double> rrfScoreMap,
            Map<String, Double> rerankScoreMap,
            String queryText,
            double minScore,
            boolean filterThreshold) {
        if (rerankedDocs == null || rerankedDocs.isEmpty()) {
            return List.of();
        }
        double maxRrf = 0.0;
        if (rrfScoreMap != null) {
            for (Double v : rrfScoreMap.values()) {
                if (v != null && v > maxRrf) {
                    maxRrf = v;
                }
            }
        }
        Set<String> queryTerms = extractTerms(queryText);
        List<Document> scored = new ArrayList<>(rerankedDocs.size());
        for (Document doc : rerankedDocs) {
            String key = documentKey(doc);
            double baseRerank = rerankScoreMap != null && rerankScoreMap.containsKey(key)
                    ? rerankScoreMap.get(key)
                    : (doc.getScore() != null ? doc.getScore() : 0.0);
            double rrfNorm = (maxRrf > 0 && rrfScoreMap != null && rrfScoreMap.containsKey(key))
                    ? rrfScoreMap.get(key) / maxRrf
                    : 0.0;
            Map<String, Object> meta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();
            String sourceName = decodeSafely(String.valueOf(meta.getOrDefault("source_filename", "")))
                    .toLowerCase(Locale.ROOT);
            double titleMatch = computeTitleSpecificity(sourceName, queryTerms);
            Integer totalChunks = parseNullableInt(meta.get("total_chunks"));
            double breadthPenalty = (totalChunks != null && totalChunks >= 30 && titleMatch == 0.0) ? 0.05 : 0.0;
            double calibrated = baseRerank + 0.03 * rrfNorm + titleMatch - breadthPenalty;

            if (filterThreshold && baseRerank < minScore) {
                continue;
            }
            if (filterThreshold && totalChunks != null && totalChunks >= 30 && titleMatch == 0.0
                    && baseRerank < Math.max(0.24, minScore * 1.8)) {
                continue;
            }
            scored.add(Document.builder()
                    .id(doc.getId())
                    .text(doc.getText())
                    .metadata(doc.getMetadata())
                    .score(calibrated)
                    .build());
        }
        scored.sort(Comparator.comparingDouble((Document d) -> d.getScore() != null ? d.getScore() : 0.0).reversed());
        return scored;
    }

    private double computeTitleSpecificity(String lowerSourceName, Set<String> queryTerms) {
        if (lowerSourceName == null || lowerSourceName.isBlank() || queryTerms == null || queryTerms.isEmpty()) {
            return 0.0;
        }
        String cleanTitle = lowerSourceName.replaceFirst("\\.[a-z0-9]+$", "");
        int hits = 0;
        for (String term : queryTerms) {
            if (term.length() >= 2 && cleanTitle.contains(term)) {
                hits++;
            }
        }
        if (hits == 0) {
            return 0.0;
        }
        return Math.min(0.08, hits * 0.035);
    }

    private String decodeSafely(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return value;
        }
    }

    private Filter.Expression buildFilterExpression(Long userId, String fileName, boolean includeCommunity) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        boolean hasUser = userId != null;
        boolean hasFile = fileName != null && !fileName.isBlank();

        if (hasUser && hasFile) {
            if (includeCommunity) {
                return b.and(
                        b.or(b.eq("user_id", String.valueOf(userId)), b.eq("doc_type", "article")),
                        b.eq("source_filename", fileName)).build();
            }
            return b.and(b.eq("user_id", String.valueOf(userId)), b.eq("source_filename", fileName)).build();
        }
        if (hasUser) {
            return includeCommunity
                    ? b.or(b.eq("user_id", String.valueOf(userId)), b.eq("doc_type", "article")).build()
                    : b.eq("user_id", String.valueOf(userId)).build();
        }
        if (hasFile) {
            return b.eq("source_filename", fileName).build();
        }
        return null;
    }

    private List<Document> safeSearch(VectorStore vectorStore, SearchRequest request) {
        List<Document> docs = vectorStore.similaritySearch(request);
        return docs != null ? docs : List.of();
    }

    private String documentKey(Document doc) {
        if (doc.getId() != null && !doc.getId().isBlank()) {
            return doc.getId();
        }
        String text = doc.getText() != null ? doc.getText() : "";
        return String.valueOf(text.hashCode());
    }

    private List<RagCitationDTO> buildCitations(
            List<Document> docs,
            Map<String, Double> rrfScoreMap,
            Map<String, Double> rerankScoreMap) {
        List<RagCitationDTO> citations = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            Document doc = docs.get(i);
            Map<String, Object> meta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();

            String sourceName = String.valueOf(meta.getOrDefault("source_filename", "未命名文档"));
            String docType = String.valueOf(meta.getOrDefault("doc_type", "pdf"));
            String sectionTitle = meta.get("section_title") != null ? String.valueOf(meta.get("section_title")) : null;
            Integer pageNumber = parseNullableInt(meta.get("page_number"));
            Integer articleId = parseNullableInt(meta.get("article_id"));

            String key = documentKey(doc);
            Double score = null;
            if (rerankScoreMap != null && rerankScoreMap.containsKey(key)) {
                score = rerankScoreMap.get(key);
            } else if (rrfScoreMap != null) {
                Double rrf = rrfScoreMap.get(key);
                if (rrf != null) {
                    score = Math.min(0.99, Math.round(rrf * 2000.0) / 100.0);
                }
            }
            if (score == null) {
                score = doc.getScore();
            }

            String rawText = doc.getText() != null ? doc.getText().replaceAll("\\s+", " ").trim() : "";
            String snippet = rawText.length() > 180 ? rawText.substring(0, 180) + "..." : rawText;

            citations.add(RagCitationDTO.builder()
                    .index(i + 1)
                    .sourceName(sourceName)
                    .docType(docType)
                    .sectionTitle(sectionTitle)
                    .pageNumber(pageNumber)
                    .articleId(articleId)
                    .score(score != null ? Math.round(score * 1000.0) / 1000.0 : null)
                    .snippet(snippet)
                    .build());
        }
        return citations;
    }

    private QueryRouter.RouteType resolveRouteType(
            String mode, QueryRouter router, String question, String fileName, List<String> recentHistory) {
        if (!"advanced".equals(mode) && !"advanced_no_graph".equals(mode)) {
            return QueryRouter.RouteType.SEMANTIC_COMPLEX;
        }
        return router.route(question, fileName, recentHistory);
    }

    private List<Document> retrieveGlobalSummaryParents(
            Long userId, String fileName, int maxChunks, boolean includeCommunity) {
        RagParentChunkMapper mapper = parentChunkMapperProvider != null
                ? parentChunkMapperProvider.getIfAvailable()
                : null;
        if (mapper == null || userId == null) {
            return List.of();
        }
        try {
            LambdaQueryWrapper<RagParentChunk> wrapper = new LambdaQueryWrapper<RagParentChunk>();
            if (includeCommunity) {
                wrapper.and(w -> w.eq(RagParentChunk::getUserId, userId)
                        .or()
                        .eq(RagParentChunk::getDocType, "article"));
            } else {
                wrapper.eq(RagParentChunk::getUserId, userId);
            }
            if (fileName != null && !fileName.isBlank()) {
                wrapper.eq(RagParentChunk::getSourceFilename, fileName);
            }
            wrapper.orderByAsc(RagParentChunk::getSourceFilename)
                    .orderByAsc(RagParentChunk::getChunkOrder)
                    .last("LIMIT 48");
            List<RagParentChunk> all = mapper.selectList(wrapper);
            if (all == null || all.isEmpty()) {
                return List.of();
            }

            List<RagParentChunk> sampled = sampleEvenly(all, maxChunks);
            List<Document> docs = new ArrayList<>(sampled.size());
            for (RagParentChunk p : sampled) {
                Map<String, Object> meta = new HashMap<>();
                meta.put("user_id", String.valueOf(p.getUserId()));
                meta.put("source_filename", p.getSourceFilename());
                meta.put("doc_type", p.getDocType());
                meta.put("parent_key", p.getParentKey());
                if (p.getSectionTitle() != null) {
                    meta.put("section_title", p.getSectionTitle());
                }
                if (p.getPageNumber() != null) {
                    meta.put("page_number", p.getPageNumber());
                }
                if (p.getArticleId() != null) {
                    meta.put("article_id", p.getArticleId());
                }
                docs.add(Document.builder()
                        .id(p.getParentKey())
                        .text(p.getContent())
                        .metadata(meta)
                        .score(1.0)
                        .build());
            }
            return docs;
        } catch (Exception e) {
            log.debug("全局父级切片读取跳过: {}", e.getMessage());
            return List.of();
        }
    }

    private List<RagParentChunk> sampleEvenly(List<RagParentChunk> items, int limit) {
        if (items.size() <= limit) {
            return items;
        }
        List<RagParentChunk> sampled = new ArrayList<>(limit);
        double step = (double) (items.size() - 1) / Math.max(1, limit - 1);
        Set<Integer> pickedIdx = new HashSet<>();
        for (int i = 0; i < limit; i++) {
            int idx = (int) Math.round(i * step);
            if (pickedIdx.add(idx)) {
                sampled.add(items.get(idx));
            }
        }
        return sampled;
    }

    /**
     * 基于真实相关性得分 + 词法 Jaccard 相似度 + 全库多源分散惩罚的 MMR 去重：
     * 优先保留首个高置信精排候选，再兼顾语义覆盖与多源文档平衡。
     */
    public List<Document> applyMmrDeduplication(List<Document> rankedDocs, int targetLimit, double lambda) {
        return applyMmrDeduplication(rankedDocs, targetLimit, lambda, false, 0.0, null);
    }

    public List<Document> applyMmrDeduplication(
            List<Document> rankedDocs,
            int targetLimit,
            double lambda,
            boolean applySourceDiversity,
            double sourceRepeatPenalty) {
        return applyMmrDeduplication(rankedDocs, targetLimit, lambda, applySourceDiversity, sourceRepeatPenalty, null);
    }

    public List<Document> applyMmrDeduplication(
            List<Document> rankedDocs,
            int targetLimit,
            double lambda,
            boolean applySourceDiversity,
            double sourceRepeatPenalty,
            Map<String, Double> scoreOverrideByKey) {
        if (rankedDocs == null || rankedDocs.size() <= 1 || targetLimit <= 1) {
            return rankedDocs == null ? List.of() : rankedDocs.stream().limit(Math.max(1, targetLimit)).toList();
        }
        int limit = Math.min(targetLimit, rankedDocs.size());
        List<Set<String>> termSets = new ArrayList<>(rankedDocs.size());
        List<String> sourceNames = new ArrayList<>(rankedDocs.size());
        List<Double> effectiveScores = new ArrayList<>(rankedDocs.size());
        double maxPositiveScore = 0.0;
        for (Document doc : rankedDocs) {
            termSets.add(extractTerms(doc.getText()));
            Object src = doc.getMetadata() != null ? doc.getMetadata().get("source_filename") : null;
            sourceNames.add(src != null ? String.valueOf(src) : "");
            Double candScore = (scoreOverrideByKey != null)
                    ? scoreOverrideByKey.get(documentKey(doc))
                    : doc.getScore();
            effectiveScores.add(candScore);
            if (candScore != null && candScore > maxPositiveScore) {
                maxPositiveScore = candScore;
            }
        }

        List<Integer> remaining = new ArrayList<>();
        for (int i = 0; i < rankedDocs.size(); i++) {
            remaining.add(i);
        }

        List<Document> selected = new ArrayList<>(limit);
        List<Set<String>> selectedTerms = new ArrayList<>(limit);
        Map<String, Integer> selectedSourceCounts = new HashMap<>();

        while (selected.size() < limit && !remaining.isEmpty()) {
            int bestPos = 0;
            double bestMmr = Double.NEGATIVE_INFINITY;
            for (int pos = 0; pos < remaining.size(); pos++) {
                int candidateIdx = remaining.get(pos);
                Double effScore = effectiveScores.get(candidateIdx);
                double relevance = (maxPositiveScore > 0.0 && effScore != null)
                        ? Math.max(0.0, Math.min(1.0, effScore / maxPositiveScore))
                        : 1.0 - ((double) candidateIdx / Math.max(1, rankedDocs.size()));
                double maxSim = 0.0;
                Set<String> candSet = termSets.get(candidateIdx);
                for (Set<String> selSet : selectedTerms) {
                    maxSim = Math.max(maxSim, jaccardSimilarity(candSet, selSet));
                }
                double sourcePenalty = 0.0;
                if (applySourceDiversity && sourceRepeatPenalty > 0.0) {
                    String srcName = sourceNames.get(candidateIdx);
                    if (!srcName.isEmpty()) {
                        sourcePenalty = sourceRepeatPenalty * selectedSourceCounts.getOrDefault(srcName, 0);
                    }
                }
                double mmrScore = lambda * relevance - (1.0 - lambda) * maxSim - sourcePenalty;
                if (mmrScore > bestMmr) {
                    bestMmr = mmrScore;
                    bestPos = pos;
                }
            }
            int chosenIdx = remaining.remove(bestPos);
            selected.add(rankedDocs.get(chosenIdx));
            selectedTerms.add(termSets.get(chosenIdx));
            String chosenSrc = sourceNames.get(chosenIdx);
            if (!chosenSrc.isEmpty()) {
                selectedSourceCounts.merge(chosenSrc, 1, Integer::sum);
            }
        }
        return selected;
    }

    private double jaccardSimilarity(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        int intersection = 0;
        Set<String> smaller = a.size() <= b.size() ? a : b;
        Set<String> larger = a.size() <= b.size() ? b : a;
        for (String term : smaller) {
            if (larger.contains(term)) {
                intersection++;
            }
        }
        int union = a.size() + b.size() - intersection;
        return union > 0 ? (double) intersection / union : 0.0;
    }

    private ParentHydrationOutcome hydrateParentChunks(List<Document> childDocs, List<RagCitationDTO> childCitations) {
        if (childDocs == null || childDocs.isEmpty()) {
            return new ParentHydrationOutcome(List.of(), List.of(), 0);
        }
        RagParentChunkMapper mapper = parentChunkMapperProvider != null
                ? parentChunkMapperProvider.getIfAvailable()
                : null;
        if (mapper == null) {
            return new ParentHydrationOutcome(childDocs, childCitations, 0);
        }

        List<String> parentKeys = new ArrayList<>();
        for (Document doc : childDocs) {
            Object pk = doc.getMetadata() != null ? doc.getMetadata().get("parent_key") : null;
            if (pk != null && !String.valueOf(pk).isBlank()) {
                parentKeys.add(String.valueOf(pk));
            }
        }
        if (parentKeys.isEmpty()) {
            return new ParentHydrationOutcome(childDocs, childCitations, 0);
        }

        Map<String, RagParentChunk> parentByKey = new HashMap<>();
        Map<String, List<RagParentChunk>> neighborSiblingsBySource = new HashMap<>();
        try {
            List<RagParentChunk> parents = mapper.selectList(
                    new LambdaQueryWrapper<RagParentChunk>().in(RagParentChunk::getParentKey, parentKeys));
            if (parents != null) {
                Set<String> shortSources = new HashSet<>();
                Long ownerId = null;
                for (RagParentChunk p : parents) {
                    parentByKey.put(p.getParentKey(), p);
                    if (p.getContent() != null && p.getContent().length() < SHORT_PARENT_EXPAND_THRESHOLD
                            && p.getSourceFilename() != null && p.getChunkOrder() != null) {
                        shortSources.add(p.getSourceFilename());
                        if (ownerId == null) {
                            ownerId = p.getUserId();
                        }
                    }
                }
                if (!shortSources.isEmpty() && ownerId != null) {
                    List<RagParentChunk> sourceChunks = mapper.selectList(
                            new LambdaQueryWrapper<RagParentChunk>()
                                    .eq(RagParentChunk::getUserId, ownerId)
                                    .in(RagParentChunk::getSourceFilename, shortSources)
                                    .orderByAsc(RagParentChunk::getChunkOrder));
                    if (sourceChunks != null) {
                        for (RagParentChunk sc : sourceChunks) {
                            neighborSiblingsBySource
                                    .computeIfAbsent(sc.getSourceFilename(), k -> new ArrayList<>())
                                    .add(sc);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("父级切片回溯失败，沿用子切片上下文: {}", e.getMessage());
            return new ParentHydrationOutcome(childDocs, childCitations, 0);
        }

        if (parentByKey.isEmpty()) {
            return new ParentHydrationOutcome(childDocs, childCitations, 0);
        }

        List<Document> hydratedDocs = new ArrayList<>(childDocs.size());
        List<RagCitationDTO> dedupedCitations = new ArrayList<>(childCitations.size());
        Set<String> seenParents = new HashSet<>();
        int expandedCount = 0;

        for (int i = 0; i < childDocs.size(); i++) {
            Document child = childDocs.get(i);
            RagCitationDTO citation = i < childCitations.size() ? childCitations.get(i) : null;
            Object pkObj = child.getMetadata() != null ? child.getMetadata().get("parent_key") : null;
            String parentKey = pkObj != null ? String.valueOf(pkObj) : null;

            if (parentKey != null && parentByKey.containsKey(parentKey)) {
                if (!seenParents.add(parentKey)) {
                    continue;
                }
                RagParentChunk parent = parentByKey.get(parentKey);
                String mergedContent = mergeAdjacentShortParents(parent, neighborSiblingsBySource, seenParents);
                if (mergedContent != null && !mergedContent.isBlank()) {
                    hydratedDocs.add(Document.builder()
                            .id(child.getId())
                            .text(mergedContent)
                            .metadata(child.getMetadata())
                            .score(child.getScore())
                            .build());
                    expandedCount++;
                } else {
                    hydratedDocs.add(child);
                }
            } else {
                hydratedDocs.add(child);
            }

            if (citation != null) {
                citation.setIndex(dedupedCitations.size() + 1);
                dedupedCitations.add(citation);
            }
        }
        return new ParentHydrationOutcome(hydratedDocs, dedupedCitations, expandedCount);
    }

    private String mergeAdjacentShortParents(
            RagParentChunk center,
            Map<String, List<RagParentChunk>> siblingsBySource,
            Set<String> seenParents) {
        String baseText = center.getContent();
        if (baseText == null || baseText.length() >= SHORT_PARENT_EXPAND_THRESHOLD
                || center.getSourceFilename() == null || center.getChunkOrder() == null) {
            return baseText;
        }
        List<RagParentChunk> siblings = siblingsBySource.get(center.getSourceFilename());
        if (siblings == null || siblings.size() <= 1) {
            return baseText;
        }
        int order = center.getChunkOrder();
        StringBuilder merged = new StringBuilder();
        RagParentChunk prev = null;
        RagParentChunk next = null;
        for (RagParentChunk sc : siblings) {
            if (sc.getChunkOrder() == null) {
                continue;
            }
            if (sc.getChunkOrder() == order - 1) {
                prev = sc;
            } else if (sc.getChunkOrder() == order + 1) {
                next = sc;
            }
        }
        if (prev != null && prev.getContent() != null && seenParents.add(prev.getParentKey())) {
            merged.append(prev.getContent()).append("\n\n");
        }
        merged.append(baseText);
        if (next != null && next.getContent() != null
                && merged.length() + next.getContent().length() + 2 <= MAX_HYDRATED_PARENT_CHARS
                && seenParents.add(next.getParentKey())) {
            merged.append("\n\n").append(next.getContent());
        }
        return merged.toString();
    }

    private record ParentHydrationOutcome(
            List<Document> documents,
            List<RagCitationDTO> citations,
            int expandedCount) {
    }

    private Integer parseNullableInt(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number num) {
            return num.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}

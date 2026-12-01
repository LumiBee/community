package com.lumibee.hive.rag;

import com.lumibee.hive.dto.RagCitationDTO;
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
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Advanced RAG 混合检索引擎：
 * 1. Query Rewriting（查询重写，支持开关用于 Naive vs. Advanced 消融对比）
 * 2. 双路召回（原查询 + 重写查询向量召回，带相似度阈值与用户隔离过滤）
 * 3. 词法关键词匹配打分（支持中英文分词/二元组）+ 倒数排名融合（RRF, k=60）
 * 4. 输出带出处元数据的引用列表（Citations）
 */
@Component
@Log4j2
public class HybridRagRetriever {

    private static final int RRF_K = 60;
    private static final double DEFAULT_SIMILARITY_THRESHOLD = 0.42;
    private static final int DEFAULT_TOP_K = 5;
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[a-zA-Z0-9_+#.-]+|[\\u4e00-\\u9fa5]+");

    private final ObjectProvider<QueryRewriter> queryRewriterProvider;

    public HybridRagRetriever(ObjectProvider<QueryRewriter> queryRewriterProvider) {
        this.queryRewriterProvider = queryRewriterProvider;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class RetrievalResult {
        private String originalQuery;
        private String rewrittenQuery;
        private String mode;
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

        int finalTopK = topK > 0 ? topK : DEFAULT_TOP_K;
        String mode = advancedMode ? "advanced" : "naive";
        Filter.Expression filterExpression = buildFilterExpression(userId, fileName);

        if (!advancedMode) {
            SearchRequest.Builder builder = SearchRequest.builder()
                    .query(question)
                    .topK(finalTopK);
            if (filterExpression != null) {
                builder.filterExpression(filterExpression);
            }
            List<Document> naiveDocs = safeSearch(vectorStore, builder.build());
            return RetrievalResult.builder()
                    .originalQuery(question)
                    .rewrittenQuery(question)
                    .mode(mode)
                    .documents(naiveDocs)
                    .citations(buildCitations(naiveDocs, null))
                    .build();
        }

        // 1. 查询重写（失败时自动降级回原始问题）
        String rewrittenQuery = rewriteSafely(question);

        // 2. 扩大候选池双路向量召回（带相似度阈值过滤）
        int candidateK = Math.max(finalTopK * 2, 10);
        List<Document> primaryCandidates = safeSearch(
                vectorStore,
                buildSearchRequest(rewrittenQuery, candidateK, DEFAULT_SIMILARITY_THRESHOLD, filterExpression));

        List<Document> secondaryCandidates = List.of();
        if (!rewrittenQuery.equalsIgnoreCase(question.trim())) {
            secondaryCandidates = safeSearch(
                    vectorStore,
                    buildSearchRequest(question, candidateK, DEFAULT_SIMILARITY_THRESHOLD, filterExpression));
        }

        // 若高阈值未命中（如"总结核心内容/提炼结论"等泛化总结类问题），自动放宽阈值回退召回
        if (primaryCandidates.isEmpty() && secondaryCandidates.isEmpty()) {
            primaryCandidates = safeSearch(
                    vectorStore,
                    buildSearchRequest(question, candidateK, 0.0, filterExpression));
        }

        // 3. 去重合并候选文档，同时保留各路向量排名
        Map<String, Document> docByKey = new LinkedHashMap<>();
        Map<String, Integer> primaryRank = new HashMap<>();
        Map<String, Integer> secondaryRank = new HashMap<>();

        int rank = 1;
        for (Document doc : primaryCandidates) {
            String key = documentKey(doc);
            docByKey.putIfAbsent(key, doc);
            primaryRank.putIfAbsent(key, rank++);
        }

        rank = 1;
        for (Document doc : secondaryCandidates) {
            String key = documentKey(doc);
            docByKey.putIfAbsent(key, doc);
            secondaryRank.putIfAbsent(key, rank++);
        }

        if (docByKey.isEmpty()) {
            return RetrievalResult.builder()
                    .originalQuery(question)
                    .rewrittenQuery(rewrittenQuery)
                    .mode(mode)
                    .documents(List.of())
                    .citations(List.of())
                    .build();
        }

        // 4. 词法/BM25 风格相关性排名 + RRF 倒数排名融合
        List<Document> fusedDocs = fuseWithRrf(
                docByKey,
                primaryRank,
                secondaryRank,
                question + " " + rewrittenQuery,
                finalTopK);

        Map<String, Double> rrfScoreMap = computeRrfScores(
                docByKey,
                primaryRank,
                secondaryRank,
                question + " " + rewrittenQuery);

        return RetrievalResult.builder()
                .originalQuery(question)
                .rewrittenQuery(rewrittenQuery)
                .mode(mode)
                .documents(fusedDocs)
                .citations(buildCitations(fusedDocs, rrfScoreMap))
                .build();
    }

    /**
     * 对候选文档集合执行 RRF（Reciprocal Rank Fusion）融合排序。
     * 公开为包级/公有方法以便单元测试直接验证融合排序正确性。
     */
    public List<Document> fuseWithRrf(
            Map<String, Document> docByKey,
            Map<String, Integer> primaryVectorRank,
            Map<String, Integer> secondaryVectorRank,
            String queryText,
            int topK) {

        Map<String, Double> rrfScores = computeRrfScores(docByKey, primaryVectorRank, secondaryVectorRank, queryText);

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
            String queryText) {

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

        Map<String, Double> rrfScores = new HashMap<>();
        for (String key : docByKey.keySet()) {
            double score = 0.0;
            Integer pRank = primaryVectorRank.get(key);
            if (pRank != null) {
                score += 1.0 / (RRF_K + pRank);
            }
            Integer sRank = secondaryVectorRank.get(key);
            if (sRank != null) {
                score += 0.85 / (RRF_K + sRank);
            }
            Integer lRank = lexicalRank.get(key);
            if (lRank != null) {
                score += 0.9 / (RRF_K + lRank);
            }
            rrfScores.put(key, score);
        }
        return rrfScores;
    }

    /**
     * 轻量词法相关性打分（支持英文词元 + 中文单字/双字 bigram 覆盖率与词频饱和度）
     */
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
                // BM25 风格词频饱和项 tf / (tf + 1.2)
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

    private String rewriteSafely(String question) {
        try {
            QueryRewriter rewriter = queryRewriterProvider.getIfAvailable();
            if (rewriter == null) {
                return question;
            }
            String rewritten = rewriter.rewriteQuery(question);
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

    private Filter.Expression buildFilterExpression(Long userId, String fileName) {
        FilterExpressionBuilder b = new FilterExpressionBuilder();
        boolean hasUser = userId != null;
        boolean hasFile = fileName != null && !fileName.isBlank();

        if (hasUser && hasFile) {
            return b.and(
                    b.eq("user_id", String.valueOf(userId)),
                    b.eq("source_filename", fileName)).build();
        }
        if (hasUser) {
            return b.eq("user_id", String.valueOf(userId)).build();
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

    private List<RagCitationDTO> buildCitations(List<Document> docs, Map<String, Double> rrfScoreMap) {
        List<RagCitationDTO> citations = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            Document doc = docs.get(i);
            Map<String, Object> meta = doc.getMetadata() != null ? doc.getMetadata() : Map.of();

            String sourceName = String.valueOf(meta.getOrDefault("source_filename", "未命名文档"));
            String docType = String.valueOf(meta.getOrDefault("doc_type", "pdf"));
            Integer pageNumber = parseNullableInt(meta.get("page_number"));
            Integer articleId = parseNullableInt(meta.get("article_id"));

            Double score = doc.getScore();
            if (score == null && rrfScoreMap != null) {
                Double rrf = rrfScoreMap.get(documentKey(doc));
                if (rrf != null) {
                    // 归一化到便于阅读的 0~1 相关度分值展示
                    score = Math.min(0.99, Math.round(rrf * 2200.0) / 100.0);
                }
            }

            String rawText = doc.getText() != null ? doc.getText().replaceAll("\\s+", " ").trim() : "";
            String snippet = rawText.length() > 180 ? rawText.substring(0, 180) + "..." : rawText;

            citations.add(RagCitationDTO.builder()
                    .index(i + 1)
                    .sourceName(sourceName)
                    .docType(docType)
                    .pageNumber(pageNumber)
                    .articleId(articleId)
                    .score(score != null ? Math.round(score * 1000.0) / 1000.0 : null)
                    .snippet(snippet)
                    .build());
        }
        return citations;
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

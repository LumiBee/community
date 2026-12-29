package com.lumibee.hive.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.RagCitationDTO;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 基于用户知识库版本号的 O(1) 失效检索缓存：
 * 仅对无历史依赖的单轮检索结果做短时 Redis 缓存，并在用户新增/修改/删除文档时自增版本号瞬时失效。
 */
@Service
@Log4j2
public class RagRetrievalCacheService {

    private static final String VERSION_KEY_PREFIX = "hive:rag:kb:ver:";
    private static final String COMMUNITY_VERSION_KEY = "hive:rag:kb:ver:community";
    private static final String CACHE_KEY_PREFIX = "hive:rag:ret:cache:";
    private static final Duration CACHE_TTL = Duration.ofMinutes(30);
    private static final Duration VERSION_TTL = Duration.ofDays(30);

    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final ObjectMapper objectMapper;

    public RagRetrievalCacheService(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectMapper objectMapper) {
        this.redisTemplateProvider = redisTemplateProvider;
        this.objectMapper = objectMapper;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CachedDoc {
        private String id;
        private String text;
        private Map<String, Object> metadata;
        private Double score;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CachedRetrievalPayload {
        private String originalQuery;
        private String rewrittenQuery;
        private String mode;
        private String routeType;
        private int vectorCandidateCount;
        private int bm25CandidateCount;
        private int parentExpandedCount;
        private boolean rerankApplied;
        private List<CachedDoc> documents;
        private List<RagCitationDTO> citations;
    }

    public void invalidateUserCache(Long userId) {
        if (userId == null) {
            return;
        }
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null) {
            return;
        }
        try {
            String verKey = VERSION_KEY_PREFIX + userId;
            redis.opsForValue().increment(verKey);
            redis.expire(verKey, VERSION_TTL);
        } catch (Exception e) {
            log.debug("递增用户 RAG 缓存版本失败（已忽略）: {}", e.getMessage());
        }
    }

    public void invalidateCommunityCache() {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null) {
            return;
        }
        try {
            redis.opsForValue().increment(COMMUNITY_VERSION_KEY);
            redis.expire(COMMUNITY_VERSION_KEY, VERSION_TTL);
        } catch (Exception e) {
            log.debug("递增社区 RAG 缓存版本失败（已忽略）: {}", e.getMessage());
        }
    }

    public HybridRagRetriever.RetrievalResult get(
            Long userId,
            String fileName,
            String mode,
            String question,
            int topK,
            long startNanos) {
        return get(userId, fileName, mode, question, topK, false, startNanos);
    }

    public HybridRagRetriever.RetrievalResult get(
            Long userId,
            String fileName,
            String mode,
            String question,
            int topK,
            boolean includeCommunity,
            long startNanos) {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null || question == null || question.isBlank()) {
            return null;
        }
        try {
            String key = buildCacheKey(redis, userId, fileName, mode, question, topK, includeCommunity);
            String json = redis.opsForValue().get(key);
            if (json == null || json.isBlank()) {
                return null;
            }
            CachedRetrievalPayload payload = objectMapper.readValue(json, CachedRetrievalPayload.class);
            List<Document> docs = new ArrayList<>();
            if (payload.getDocuments() != null) {
                for (CachedDoc cd : payload.getDocuments()) {
                    docs.add(Document.builder()
                            .id(cd.getId())
                            .text(cd.getText())
                            .metadata(cd.getMetadata() != null ? cd.getMetadata() : Map.of())
                            .score(cd.getScore())
                            .build());
                }
            }
            long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
            return HybridRagRetriever.RetrievalResult.builder()
                    .originalQuery(payload.getOriginalQuery())
                    .rewrittenQuery(payload.getRewrittenQuery())
                    .mode(payload.getMode())
                    .routeType(payload.getRouteType())
                    .vectorCandidateCount(payload.getVectorCandidateCount())
                    .bm25CandidateCount(payload.getBm25CandidateCount())
                    .parentExpandedCount(payload.getParentExpandedCount())
                    .cacheHit(true)
                    .rerankApplied(payload.isRerankApplied())
                    .latencyMs(latencyMs)
                    .documents(docs)
                    .citations(payload.getCitations() != null ? payload.getCitations() : List.of())
                    .build();
        } catch (Exception e) {
            log.debug("读取 RAG 检索缓存跳过: {}", e.getMessage());
            return null;
        }
    }

    public void put(
            Long userId,
            String fileName,
            String mode,
            String question,
            int topK,
            HybridRagRetriever.RetrievalResult result) {
        put(userId, fileName, mode, question, topK, false, result);
    }

    public void put(
            Long userId,
            String fileName,
            String mode,
            String question,
            int topK,
            boolean includeCommunity,
            HybridRagRetriever.RetrievalResult result) {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null || result == null || question == null || question.isBlank()) {
            return;
        }
        try {
            String key = buildCacheKey(redis, userId, fileName, mode, question, topK, includeCommunity);
            List<CachedDoc> docs = new ArrayList<>();
            if (result.getDocuments() != null) {
                for (Document doc : result.getDocuments()) {
                    docs.add(new CachedDoc(doc.getId(), doc.getText(), doc.getMetadata(), doc.getScore()));
                }
            }
            CachedRetrievalPayload payload = new CachedRetrievalPayload(
                    result.getOriginalQuery(),
                    result.getRewrittenQuery(),
                    result.getMode(),
                    result.getRouteType(),
                    result.getVectorCandidateCount(),
                    result.getBm25CandidateCount(),
                    result.getParentExpandedCount(),
                    result.isRerankApplied(),
                    docs,
                    result.getCitations());
            redis.opsForValue().set(key, objectMapper.writeValueAsString(payload), CACHE_TTL);
        } catch (Exception e) {
            log.debug("写入 RAG 检索缓存跳过: {}", e.getMessage());
        }
    }

    private String buildCacheKey(
            StringRedisTemplate redis,
            Long userId,
            String fileName,
            String mode,
            String question,
            int topK,
            boolean includeCommunity) {
        String userScope = userId != null ? String.valueOf(userId) : "anon";
        String version = "0";
        if (userId != null) {
            String v = redis.opsForValue().get(VERSION_KEY_PREFIX + userId);
            if (v != null && !v.isBlank()) {
                version = v;
            }
        }
        String communityVersion = "0";
        if (includeCommunity) {
            String cv = redis.opsForValue().get(COMMUNITY_VERSION_KEY);
            if (cv != null && !cv.isBlank()) {
                communityVersion = cv;
            }
        }
        String normalizedQuery = question.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        String scopeFile = fileName != null ? fileName.trim() : "";
        String raw = userScope + "|" + version + "|" + includeCommunity + ":" + communityVersion
                + "|" + mode + "|" + topK + "|" + scopeFile + "|" + normalizedQuery;
        return CACHE_KEY_PREFIX + userScope + ":" + version + ":" + sha256Hex(raw);
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}

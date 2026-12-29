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
import org.springframework.data.redis.core.script.DefaultRedisScript;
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
 * 基于用户/社区版本号快照 + Lua 原子校验回填的 O(1) 失效检索缓存，消除并发写入期间的脏回填竞态。
 * 版本号键不设 TTL（配合 Redis volatile-lru 策略避免误逐）。
 */
@Service
@Log4j2
public class RagRetrievalCacheService {

    private static final String VERSION_KEY_PREFIX = "hive:rag:kb:ver:";
    private static final String COMMUNITY_VERSION_KEY = "hive:rag:kb:ver:community";
    private static final String CACHE_KEY_PREFIX = "hive:rag:ret:cache:";
    private static final Duration CACHE_TTL = Duration.ofMinutes(30);

    private static final DefaultRedisScript<Long> PUT_IF_VERSION_MATCHES_SCRIPT = new DefaultRedisScript<>(
            """
            local curUser = redis.call('GET', KEYS[1]) or '0'
            if curUser ~= ARGV[1] then return 0 end
            if ARGV[5] == '1' then
                local curComm = redis.call('GET', KEYS[2]) or '0'
                if curComm ~= ARGV[2] then return 0 end
            end
            redis.call('SET', KEYS[3], ARGV[3], 'EX', tonumber(ARGV[4]))
            return 1
            """,
            Long.class);

    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final ObjectMapper objectMapper;

    public RagRetrievalCacheService(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectMapper objectMapper) {
        this.redisTemplateProvider = redisTemplateProvider;
        this.objectMapper = objectMapper;
    }

    public record CacheVersionSnapshot(String userVersion, String communityVersion) {
    }

    public record CacheLookupResult(CacheVersionSnapshot snapshot, HybridRagRetriever.RetrievalResult hit) {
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
            redis.opsForValue().increment(VERSION_KEY_PREFIX + userId);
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
        } catch (Exception e) {
            log.debug("递增社区 RAG 缓存版本失败（已忽略）: {}", e.getMessage());
        }
    }

    public CacheLookupResult getWithSnapshot(
            Long userId,
            String fileName,
            String mode,
            String question,
            int topK,
            boolean includeCommunity,
            long startNanos) {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null || question == null || question.isBlank()) {
            return new CacheLookupResult(null, null);
        }
        try {
            CacheVersionSnapshot snapshot = captureSnapshot(redis, userId, includeCommunity);
            String key = buildCacheKey(userId, snapshot, fileName, mode, question, topK, includeCommunity);
            String json = redis.opsForValue().get(key);
            if (json == null || json.isBlank()) {
                return new CacheLookupResult(snapshot, null);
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
            HybridRagRetriever.RetrievalResult hit = HybridRagRetriever.RetrievalResult.builder()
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
            return new CacheLookupResult(snapshot, hit);
        } catch (Exception e) {
            log.debug("读取 RAG 检索缓存跳过: {}", e.getMessage());
            return new CacheLookupResult(null, null);
        }
    }

    public HybridRagRetriever.RetrievalResult get(
            Long userId, String fileName, String mode, String question, int topK, long startNanos) {
        return getWithSnapshot(userId, fileName, mode, question, topK, false, startNanos).hit();
    }

    public HybridRagRetriever.RetrievalResult get(
            Long userId, String fileName, String mode, String question, int topK, boolean includeCommunity, long startNanos) {
        return getWithSnapshot(userId, fileName, mode, question, topK, includeCommunity, startNanos).hit();
    }

    public void put(
            Long userId, String fileName, String mode, String question, int topK, HybridRagRetriever.RetrievalResult result) {
        putIfVersionMatches(userId, fileName, mode, question, topK, false, null, result);
    }

    public void put(
            Long userId, String fileName, String mode, String question, int topK, boolean includeCommunity, HybridRagRetriever.RetrievalResult result) {
        putIfVersionMatches(userId, fileName, mode, question, topK, includeCommunity, null, result);
    }

    public void putIfVersionMatches(
            Long userId,
            String fileName,
            String mode,
            String question,
            int topK,
            boolean includeCommunity,
            CacheVersionSnapshot snapshot,
            HybridRagRetriever.RetrievalResult result) {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null || result == null || question == null || question.isBlank()) {
            return;
        }
        // 不缓存空结果或重排故障降级结果，避免瞬时异常污染 30 分钟
        if (result.getDocuments() == null || result.getDocuments().isEmpty()) {
            return;
        }
        try {
            CacheVersionSnapshot effSnapshot = snapshot != null ? snapshot : captureSnapshot(redis, userId, includeCommunity);
            String key = buildCacheKey(userId, effSnapshot, fileName, mode, question, topK, includeCommunity);
            List<CachedDoc> docs = new ArrayList<>();
            for (Document doc : result.getDocuments()) {
                docs.add(new CachedDoc(doc.getId(), doc.getText(), doc.getMetadata(), doc.getScore()));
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
            String json = objectMapper.writeValueAsString(payload);
            if (userId != null) {
                String userVerKey = VERSION_KEY_PREFIX + userId;
                redis.execute(
                        PUT_IF_VERSION_MATCHES_SCRIPT,
                        List.of(userVerKey, COMMUNITY_VERSION_KEY, key),
                        effSnapshot.userVersion(),
                        effSnapshot.communityVersion(),
                        json,
                        String.valueOf(CACHE_TTL.toSeconds()),
                        includeCommunity ? "1" : "0");
            } else {
                redis.opsForValue().set(key, json, CACHE_TTL);
            }
        } catch (Exception e) {
            log.debug("写入 RAG 检索缓存跳过: {}", e.getMessage());
        }
    }

    private CacheVersionSnapshot captureSnapshot(StringRedisTemplate redis, Long userId, boolean includeCommunity) {
        String userVer = "0";
        String commVer = "0";
        if (userId != null && includeCommunity) {
            List<String> values = redis.opsForValue().multiGet(List.of(VERSION_KEY_PREFIX + userId, COMMUNITY_VERSION_KEY));
            if (values != null && values.size() >= 2) {
                if (values.get(0) != null && !values.get(0).isBlank()) userVer = values.get(0);
                if (values.get(1) != null && !values.get(1).isBlank()) commVer = values.get(1);
            }
        } else if (userId != null) {
            String v = redis.opsForValue().get(VERSION_KEY_PREFIX + userId);
            if (v != null && !v.isBlank()) userVer = v;
        } else if (includeCommunity) {
            String cv = redis.opsForValue().get(COMMUNITY_VERSION_KEY);
            if (cv != null && !cv.isBlank()) commVer = cv;
        }
        return new CacheVersionSnapshot(userVer, commVer);
    }

    private String buildCacheKey(
            Long userId,
            CacheVersionSnapshot snapshot,
            String fileName,
            String mode,
            String question,
            int topK,
            boolean includeCommunity) {
        String userScope = userId != null ? String.valueOf(userId) : "anon";
        String normalizedQuery = question.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        String scopeFile = fileName != null ? fileName.trim() : "";
        String raw = userScope + "|" + snapshot.userVersion() + "|" + includeCommunity + ":" + snapshot.communityVersion()
                + "|" + mode + "|" + topK + "|" + scopeFile + "|" + normalizedQuery;
        return CACHE_KEY_PREFIX + userScope + ":" + snapshot.userVersion() + ":" + sha256Hex(raw);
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

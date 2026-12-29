package com.lumibee.hive.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.service.ArticleRepository;
import com.lumibee.hive.utils.IpAddressUtil;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.log4j.Log4j2;

@RestController
@RequestMapping("/search")
@Tag(name = "搜索管理", description = "搜索相关的 API 接口")
@Log4j2
public class SearchController {

    private static final int MAX_OVERVIEW_QUERY_LENGTH = 120;
    private static final int MAX_OVERVIEW_REQUESTS_PER_MINUTE = 10;
    private static final int LOCAL_CACHE_CAPACITY = 128;
    private static final Duration OVERVIEW_CACHE_TTL = Duration.ofMinutes(15);
    private static final String OVERVIEW_CACHE_PREFIX = "hive:search:overview:";
    private static final String OVERVIEW_RATE_LIMIT_PREFIX = "hive:search:overview:rl:";
    private static final ObjectMapper FALLBACK_MAPPER = new ObjectMapper();

    private static final String OVERVIEW_PROMPT = """
            你是 LumiBee 社区的搜索概览助手。请基于下方编号的【站内文章片段】，用简洁客观的中文为用户的问题或关键词提供一份综合概览（150~260字），在对应观点句末标注 [1]、[2] 等出处编号，禁止编造文章未提及的内容。

            【站内文章片段】：
            %s
            """;

    @Autowired(required = false)
    private ArticleRepository articleRepository;

    @Autowired(required = false)
    private ArticleMapper articleMapper;

    @Autowired(required = false)
    private com.lumibee.hive.mapper.UserMapper userMapper;

    @Autowired(required = false)
    private ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;

    @Autowired(required = false)
    private ObjectProvider<StringRedisTemplate> stringRedisTemplateProvider;

    @Autowired(required = false)
    private ObjectProvider<ObjectMapper> objectMapperProvider;

    private final Map<String, LocalCacheEntry> localOverviewCache = Collections.synchronizedMap(
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, LocalCacheEntry> eldest) {
                    return size() > LOCAL_CACHE_CAPACITY;
                }
            });

    private final ConcurrentHashMap<String, IpWindowCounter> localRateLimits = new ConcurrentHashMap<>();

    @GetMapping
    @Operation(summary = "搜索文章", description = "根据查询关键词搜索文章（ES 离线时自动降级到 MySQL 模糊搜索）")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "搜索成功")
    })
    public ResponseEntity<List<ArticleDocument>> search(
            @Parameter(description = "搜索查询关键词") @RequestParam("query") String query) {
        if (query == null || query.isBlank()) {
            return ResponseEntity.ok(Collections.emptyList());
        }
        return ResponseEntity.ok(executeSearch(query.trim()));
    }

    public ResponseEntity<Map<String, Object>> searchOverview(String query) {
        return searchOverview(query, null);
    }

    @GetMapping("/overview")
    @Operation(summary = "AI 搜索概览", description = "综合站内匹配度最高的文章生成带出处的 AI 搜索概览（含结果缓存与 IP 限流防护）")
    public ResponseEntity<Map<String, Object>> searchOverview(
            @Parameter(description = "搜索查询关键词") @RequestParam("query") String query,
            HttpServletRequest request) {
        if (query == null || query.isBlank()) {
            return ResponseEntity.ok(Map.of("query", "", "summary", "", "sources", List.of()));
        }
        String trimmed = query.trim();
        if (trimmed.length() > MAX_OVERVIEW_QUERY_LENGTH) {
            return ResponseEntity.badRequest().body(Map.of(
                    "message", "搜索关键词长度不能超过 " + MAX_OVERVIEW_QUERY_LENGTH + " 个字符"));
        }

        String cacheKey = OVERVIEW_CACHE_PREFIX + sha256Hex(trimmed.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT));
        Map<String, Object> cachedPayload = readCachedOverview(cacheKey);
        if (cachedPayload != null) {
            Map<String, Object> hitResponse = new LinkedHashMap<>(cachedPayload);
            hitResponse.put("cached", true);
            return ResponseEntity.ok(hitResponse);
        }

        String clientIp = request != null ? IpAddressUtil.getClientIpAddress(request) : "local";
        if (!allowOverviewRequest(clientIp)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of(
                    "message", "AI 搜索概览请求过于频繁，请稍后再试"));
        }

        List<ArticleDocument> docs = executeSearch(trimmed);
        if (docs.isEmpty()) {
            return ResponseEntity.ok(Map.of(
                    "query", trimmed,
                    "summary", "暂未检索到与「" + trimmed + "」直接匹配的社区文章，建议更换关键词或使用个人知识库检索。",
                    "sources", List.of(),
                    "cached", false));
        }

        int limit = Math.min(5, docs.size());
        List<Map<String, Object>> sources = new ArrayList<>();
        StringBuilder contextBuilder = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            ArticleDocument doc = docs.get(i);
            String snippet = resolveSnippet(doc);
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("index", i + 1);
            source.put("articleId", doc.getId());
            source.put("title", doc.getTitle());
            source.put("slug", doc.getSlug());
            source.put("excerpt", snippet);
            sources.add(source);

            contextBuilder.append("[").append(i + 1).append("] 《").append(doc.getTitle()).append("》\n")
                    .append(snippet).append("\n\n");
        }

        String summary = synthesizeOverview(trimmed, contextBuilder.toString(), sources);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", trimmed);
        payload.put("summary", summary);
        payload.put("sources", sources);
        writeCachedOverview(cacheKey, payload);

        Map<String, Object> responseBody = new LinkedHashMap<>(payload);
        responseBody.put("cached", false);
        return ResponseEntity.ok(responseBody);
    }

    private Map<String, Object> readCachedOverview(String cacheKey) {
        StringRedisTemplate redis = stringRedisTemplateProvider != null
                ? stringRedisTemplateProvider.getIfAvailable()
                : null;
        if (redis != null) {
            try {
                String json = redis.opsForValue().get(cacheKey);
                if (json != null && !json.isBlank()) {
                    return resolveMapper().readValue(json, new TypeReference<Map<String, Object>>() {});
                }
            } catch (Exception e) {
                log.debug("读取 Redis 搜索概览缓存跳过: {}", e.getMessage());
            }
        }
        synchronized (localOverviewCache) {
            LocalCacheEntry entry = localOverviewCache.get(cacheKey);
            if (entry != null) {
                if (entry.expiresAtMillis() > System.currentTimeMillis()) {
                    return entry.payload();
                }
                localOverviewCache.remove(cacheKey);
            }
        }
        return null;
    }

    private void writeCachedOverview(String cacheKey, Map<String, Object> payload) {
        StringRedisTemplate redis = stringRedisTemplateProvider != null
                ? stringRedisTemplateProvider.getIfAvailable()
                : null;
        if (redis != null) {
            try {
                String json = resolveMapper().writeValueAsString(payload);
                redis.opsForValue().set(cacheKey, json, OVERVIEW_CACHE_TTL);
            } catch (Exception e) {
                log.debug("写入 Redis 搜索概览缓存跳过: {}", e.getMessage());
            }
        }
        long expiresAt = System.currentTimeMillis() + OVERVIEW_CACHE_TTL.toMillis();
        localOverviewCache.put(cacheKey, new LocalCacheEntry(new LinkedHashMap<>(payload), expiresAt));
    }

    private boolean allowOverviewRequest(String clientIp) {
        long minuteBucket = System.currentTimeMillis() / 60_000L;
        StringRedisTemplate redis = stringRedisTemplateProvider != null
                ? stringRedisTemplateProvider.getIfAvailable()
                : null;
        if (redis != null) {
            try {
                String rlKey = OVERVIEW_RATE_LIMIT_PREFIX + clientIp + ":" + minuteBucket;
                Long count = redis.opsForValue().increment(rlKey);
                if (count != null && count == 1L) {
                    redis.expire(rlKey, Duration.ofSeconds(65));
                }
                return count == null || count <= MAX_OVERVIEW_REQUESTS_PER_MINUTE;
            } catch (Exception e) {
                log.debug("Redis 限流检查失败，回退本地固定窗口计数: {}", e.getMessage());
            }
        }

        if (localRateLimits.size() > 1000) {
            localRateLimits.entrySet().removeIf(entry -> entry.getValue().minuteBucket() != minuteBucket);
        }
        IpWindowCounter counter = localRateLimits.compute(clientIp, (k, existing) -> {
            if (existing == null || existing.minuteBucket() != minuteBucket) {
                return new IpWindowCounter(minuteBucket, new AtomicInteger(1));
            }
            existing.count().incrementAndGet();
            return existing;
        });
        return counter.count().get() <= MAX_OVERVIEW_REQUESTS_PER_MINUTE;
    }

    private ObjectMapper resolveMapper() {
        ObjectMapper mapper = objectMapperProvider != null ? objectMapperProvider.getIfAvailable() : null;
        return mapper != null ? mapper : FALLBACK_MAPPER;
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private record LocalCacheEntry(Map<String, Object> payload, long expiresAtMillis) {
    }

    private record IpWindowCounter(long minuteBucket, AtomicInteger count) {
    }

    private List<ArticleDocument> executeSearch(String trimmed) {
        if (articleRepository != null) {
            try {
                List<ArticleDocument> searchResults = articleRepository.findByTitleOrContentWithPrefix(trimmed);
                if (searchResults != null) {
                    return searchResults;
                }
            } catch (Exception e) {
                log.warn("Elasticsearch 搜索不可用，自动降级为 MySQL 模糊查询: {}", e.getMessage());
            }
        }

        if (articleMapper == null) {
            return Collections.emptyList();
        }

        QueryWrapper<Article> wrapper = new QueryWrapper<>();
        wrapper.eq("status", "published")
                .eq("deleted", 0)
                .and(w -> w.like("title", trimmed).or().like("excerpt", trimmed).or().like("content", trimmed))
                .orderByDesc("gmt_modified")
                .last("LIMIT 20");
        List<Article> fallbackArticles = articleMapper.selectList(wrapper);
        if (fallbackArticles == null) {
            return Collections.emptyList();
        }
        Map<Long, com.lumibee.hive.model.User> authorMap = Collections.emptyMap();
        if (userMapper != null) {
            List<Long> authorIds = fallbackArticles.stream()
                    .map(Article::getUserId)
                    .filter(java.util.Objects::nonNull)
                    .distinct()
                    .collect(Collectors.toList());
            if (!authorIds.isEmpty()) {
                List<com.lumibee.hive.model.User> users = userMapper.selectBatchIds(authorIds);
                if (users != null) {
                    authorMap = users.stream().collect(Collectors.toMap(
                            com.lumibee.hive.model.User::getId, u -> u, (a, b) -> a));
                }
            }
        }
        Map<Long, com.lumibee.hive.model.User> finalAuthorMap = authorMap;
        return fallbackArticles.stream().map(a -> {
            ArticleDocument doc = new ArticleDocument();
            doc.setId(a.getArticleId());
            doc.setTitle(a.getTitle());
            doc.setExcerpt(a.getExcerpt());
            doc.setContent(a.getContent());
            doc.setSlug(a.getSlug());
            doc.setViewCount(a.getViewCount());
            doc.setLikes(a.getLikes());
            doc.setUserId(a.getUserId());
            com.lumibee.hive.model.User author = a.getUserId() != null ? finalAuthorMap.get(a.getUserId()) : null;
            doc.setUserName(author != null ? author.getName() : "");
            doc.setAvatarUrl(author != null ? author.getAvatarUrl() : "");
            doc.setBackgroundUrl(a.getBackgroundUrl());
            doc.setStatus("published");
            doc.setGmtModified(a.getGmtModified() != null ? a.getGmtModified().toString() : null);
            return doc;
        }).collect(Collectors.toList());
    }

    private String synthesizeOverview(String query, String contextStr, List<Map<String, Object>> sources) {
        ChatClient.Builder builder = chatClientBuilderProvider != null ? chatClientBuilderProvider.getIfAvailable() : null;
        if (builder != null) {
            try {
                String generated = builder.build()
                        .prompt()
                        .system(String.format(OVERVIEW_PROMPT, contextStr))
                        .user("请围绕「" + query + "」生成搜索综合概览")
                        .call()
                        .content();
                if (generated != null && !generated.isBlank()) {
                    return generated.trim();
                }
            } catch (Exception e) {
                log.warn("AI 搜索概览生成降级为摘要聚合: {}", e.getMessage());
            }
        }

        StringBuilder fallback = new StringBuilder("站内共检索到与「" + query + "」相关的精选文章：");
        for (Map<String, Object> src : sources) {
            fallback.append("\n[").append(src.get("index")).append("] 《").append(src.get("title")).append("》");
            String excerpt = String.valueOf(src.getOrDefault("excerpt", ""));
            if (!excerpt.isBlank()) {
                fallback.append("：").append(excerpt.length() > 80 ? excerpt.substring(0, 80) + "..." : excerpt);
            }
        }
        return fallback.toString();
    }

    private String resolveSnippet(ArticleDocument doc) {
        if (doc.getExcerpt() != null && !doc.getExcerpt().isBlank()) {
            return doc.getExcerpt().trim();
        }
        if (doc.getContent() != null && !doc.getContent().isBlank()) {
            String cleaned = doc.getContent().replaceAll("\\s+", " ").trim();
            return cleaned.length() > 360 ? cleaned.substring(0, 360) + "..." : cleaned;
        }
        return "暂无摘要";
    }
}

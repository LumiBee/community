package com.lumibee.hive.cache;

import lombok.extern.log4j.Log4j2;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 二级缓存管理器：统一托管 L1 Caffeine 与 L2 Redis，并通过 Redis Pub/Sub 同步跨节点 L1 失效事件。
 */
@Log4j2
public class TwoLevelCacheManager implements CacheManager {

    public static final String EVICT_CHANNEL = "hive:cache:evict";

    private final String instanceId = UUID.randomUUID().toString();
    private final CacheManager l2CacheManager;
    private final StringRedisTemplate stringRedisTemplate;
    private final int l1MaxSize;
    private final Duration l1Ttl;
    private final ConcurrentMap<String, TwoLevelCache> cacheMap = new ConcurrentHashMap<>();

    public TwoLevelCacheManager(CacheManager l2CacheManager, StringRedisTemplate stringRedisTemplate) {
        this(l2CacheManager, stringRedisTemplate, 500, Duration.ofSeconds(60));
    }

    public TwoLevelCacheManager(
            CacheManager l2CacheManager,
            StringRedisTemplate stringRedisTemplate,
            int l1MaxSize,
            Duration l1Ttl) {
        this.l2CacheManager = l2CacheManager;
        this.stringRedisTemplate = stringRedisTemplate;
        this.l1MaxSize = l1MaxSize;
        this.l1Ttl = l1Ttl;
    }

    public String getInstanceId() {
        return instanceId;
    }

    @Override
    public Cache getCache(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        return cacheMap.computeIfAbsent(name, cacheName -> {
            Cache l2 = l2CacheManager != null ? l2CacheManager.getCache(cacheName) : null;
            return new TwoLevelCache(cacheName, l2, l1MaxSize, l1Ttl, this::publishEviction);
        });
    }

    @Override
    public Collection<String> getCacheNames() {
        Set<String> names = new LinkedHashSet<>(cacheMap.keySet());
        if (l2CacheManager != null && l2CacheManager.getCacheNames() != null) {
            names.addAll(l2CacheManager.getCacheNames());
        }
        return Collections.unmodifiableSet(names);
    }

    public void evictLocalCacheEntry(String cacheName, Object key) {
        TwoLevelCache cache = cacheMap.get(cacheName);
        if (cache != null) {
            cache.evictLocal(key);
        }
    }

    public void clearLocalCache(String cacheName) {
        TwoLevelCache cache = cacheMap.get(cacheName);
        if (cache != null) {
            cache.clearLocal();
        }
    }

    public void clearLocalCachesByPrefix(String cacheNamePrefix) {
        if (cacheNamePrefix == null || cacheNamePrefix.isBlank()) {
            clearAllLocalCaches();
            return;
        }
        for (var entry : cacheMap.entrySet()) {
            if (entry.getKey().equals(cacheNamePrefix) || entry.getKey().startsWith(cacheNamePrefix)) {
                entry.getValue().clearLocal();
            }
        }
    }

    public void clearAllLocalCaches() {
        cacheMap.values().forEach(TwoLevelCache::clearLocal);
    }

    /**
     * 根据 Redis 匹配模式同步清理对应的 L1 本地缓存并发送失效广播。
     */
    public void evictLocalByRedisPattern(String strippedPattern) {
        if (strippedPattern == null || strippedPattern.isBlank() || "*".equals(strippedPattern)) {
            clearAllLocalCaches();
            publishEviction("*", "*");
            return;
        }

        if (!strippedPattern.contains("*")) {
            String matchedCache = findLongestMatchingCacheName(strippedPattern);
            if (matchedCache != null && strippedPattern.length() > matchedCache.length() + 2
                    && strippedPattern.startsWith(matchedCache + "::")) {
                String key = strippedPattern.substring(matchedCache.length() + 2);
                evictLocalCacheEntry(matchedCache, key);
                publishEviction(matchedCache, key);
                return;
            }
        }

        int starIdx = strippedPattern.indexOf('*');
        String beforeStar = starIdx >= 0 ? strippedPattern.substring(0, starIdx) : strippedPattern;
        while (beforeStar.endsWith(":")) {
            beforeStar = beforeStar.substring(0, beforeStar.length() - 1);
        }
        if (beforeStar.isEmpty()) {
            clearAllLocalCaches();
            publishEviction("*", "*");
            return;
        }

        String matchedCache = findLongestMatchingCacheName(beforeStar);
        if (matchedCache != null && beforeStar.equals(matchedCache)) {
            clearLocalCache(matchedCache);
            publishEviction(matchedCache, "*");
        } else {
            clearLocalCachesByPrefix(beforeStar);
            publishEviction(beforeStar + "*", "*");
        }
    }

    public void publishEviction(String cacheName, String keyOrWildcard) {
        if (stringRedisTemplate == null || cacheName == null) {
            return;
        }
        String safeKey = keyOrWildcard != null ? keyOrWildcard : "*";
        String payload = instanceId + "|" + cacheName + "|" + safeKey;
        try {
            stringRedisTemplate.convertAndSend(EVICT_CHANNEL, payload);
        } catch (Exception e) {
            log.debug("广播 L1 缓存失效消息跳过: {}", e.getMessage());
        }
    }

    public void handleRemoteInvalidation(String payload) {
        if (payload == null || payload.isBlank()) {
            return;
        }
        int firstSep = payload.indexOf('|');
        int secondSep = firstSep > 0 ? payload.indexOf('|', firstSep + 1) : -1;
        if (firstSep <= 0 || secondSep <= firstSep) {
            return;
        }
        String senderInstanceId = payload.substring(0, firstSep);
        if (this.instanceId.equals(senderInstanceId)) {
            return;
        }
        String cacheTarget = payload.substring(firstSep + 1, secondSep);
        String key = payload.substring(secondSep + 1);

        if ("*".equals(cacheTarget)) {
            clearAllLocalCaches();
        } else if (cacheTarget.endsWith("*")) {
            clearLocalCachesByPrefix(cacheTarget.substring(0, cacheTarget.length() - 1));
        } else if ("*".equals(key) || key.isEmpty()) {
            clearLocalCache(cacheTarget);
        } else {
            evictLocalCacheEntry(cacheTarget, key);
        }
    }

    private String findLongestMatchingCacheName(String target) {
        String best = null;
        for (String name : getCacheNames()) {
            if (target.equals(name) || target.startsWith(name + "::")) {
                if (best == null || name.length() > best.length()) {
                    best = name;
                }
            }
        }
        return best;
    }
}

package com.lumibee.hive.cache;

import lombok.extern.log4j.Log4j2;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentMap;

/**
 * 二级缓存管理器：统一托管 L1 Caffeine 与 L2 Redis，并通过 Redis Pub/Sub 同步跨节点 L1 失效与传播延迟采样。
 */
@Log4j2
public class TwoLevelCacheManager implements CacheManager {

    public static final String EVICT_CHANNEL = "hive:cache:evict";
    private static final int MAX_PROPAGATION_SAMPLES = 2000;

    private final String instanceId = UUID.randomUUID().toString();
    private final CacheManager l2CacheManager;
    private final StringRedisTemplate stringRedisTemplate;
    private final int l1MaxSize;
    private final Duration l1Ttl;
    private final ConcurrentMap<String, TwoLevelCache> cacheMap = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<Long> propagationSamplesUs = new ConcurrentLinkedDeque<>();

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

    public void evictLocalCacheByKeyPrefix(String cacheName, String keyPrefix) {
        TwoLevelCache cache = cacheMap.get(cacheName);
        if (cache != null) {
            cache.evictLocalByKeyPrefix(keyPrefix);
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

    public void evictLocalByRedisPattern(String strippedPattern) {
        if (strippedPattern == null || strippedPattern.isBlank() || "*".equals(strippedPattern)) {
            clearAllLocalCaches();
            publishEviction("*", "*");
            return;
        }

        String matchedCache = findLongestMatchingCacheName(strippedPattern);
        if (matchedCache != null && strippedPattern.startsWith(matchedCache + "::")) {
            String remainder = strippedPattern.substring(matchedCache.length() + 2);
            if (!remainder.contains("*")) {
                evictLocalCacheEntry(matchedCache, remainder);
                publishEviction(matchedCache, remainder);
                return;
            }
            if ("*".equals(remainder)) {
                clearLocalCache(matchedCache);
                publishEviction(matchedCache, "*");
                return;
            }
            int starIdx = remainder.indexOf('*');
            if (starIdx == remainder.length() - 1) {
                String prefix = remainder.substring(0, starIdx);
                evictLocalCacheByKeyPrefix(matchedCache, prefix);
                publishOp("KEY_PREFIX", matchedCache, prefix);
                return;
            }
            clearLocalCache(matchedCache);
            publishEviction(matchedCache, "*");
            return;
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
        String prefixMatch = findLongestMatchingCacheName(beforeStar);
        if (prefixMatch != null && beforeStar.equals(prefixMatch)) {
            clearLocalCache(prefixMatch);
            publishEviction(prefixMatch, "*");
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
        // 保持 3 段兼容前缀 instanceId|cacheName|key 并附带微秒发送时间戳供传播延迟采样
        long sentMicros = System.currentTimeMillis() * 1000L;
        String payload = instanceId + "|" + cacheName + "|" + safeKey + "|ts=" + sentMicros;
        try {
            stringRedisTemplate.convertAndSend(EVICT_CHANNEL, payload);
        } catch (Exception e) {
            log.debug("广播 L1 缓存失效消息跳过: {}", e.getMessage());
        }
    }

    private void publishOp(String op, String cacheName, String target) {
        if (stringRedisTemplate == null || cacheName == null) {
            return;
        }
        long sentMicros = System.currentTimeMillis() * 1000L;
        String payload = instanceId + "|" + cacheName + "|__op:" + op + ":" + (target != null ? target : "") + "|ts=" + sentMicros;
        try {
            stringRedisTemplate.convertAndSend(EVICT_CHANNEL, payload);
        } catch (Exception e) {
            log.debug("广播 L1 操作消息跳过: {}", e.getMessage());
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
        String rest = payload.substring(secondSep + 1);

        String key = rest;
        int tsSep = rest.lastIndexOf("|ts=");
        if (tsSep >= 0) {
            key = rest.substring(0, tsSep);
            try {
                long sentMicros = Long.parseLong(rest.substring(tsSep + 4));
                long diffUs = Math.max(0L, System.currentTimeMillis() * 1000L - sentMicros);
                propagationSamplesUs.addLast(diffUs);
                while (propagationSamplesUs.size() > MAX_PROPAGATION_SAMPLES) {
                    propagationSamplesUs.pollFirst();
                }
            } catch (NumberFormatException ignored) {
            }
        }

        if ("*".equals(cacheTarget)) {
            clearAllLocalCaches();
        } else if (cacheTarget.endsWith("*")) {
            clearLocalCachesByPrefix(cacheTarget.substring(0, cacheTarget.length() - 1));
        } else if (key.startsWith("__op:KEY_PREFIX:")) {
            evictLocalCacheByKeyPrefix(cacheTarget, key.substring("__op:KEY_PREFIX:".length()));
        } else if ("*".equals(key) || key.isEmpty()) {
            clearLocalCache(cacheTarget);
        } else {
            evictLocalCacheEntry(cacheTarget, key);
        }
    }

    public Map<String, Object> getBreakdownStats() {
        List<Map<String, Object>> caches = new ArrayList<>();
        long totalL1Hits = 0;
        long totalL1Misses = 0;
        long totalL2Hits = 0;
        long totalL2Misses = 0;
        for (TwoLevelCache cache : cacheMap.values()) {
            Map<String, Object> snap = cache.getStatsSnapshot();
            caches.add(snap);
            totalL1Hits += ((Number) snap.get("l1Hits")).longValue();
            totalL1Misses += ((Number) snap.get("l1Misses")).longValue();
            totalL2Hits += ((Number) snap.get("l2Hits")).longValue();
            totalL2Misses += ((Number) snap.get("l2Misses")).longValue();
        }
        long totalReq = totalL1Hits + totalL1Misses;
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("instanceId", instanceId);
        summary.put("l1Hits", totalL1Hits);
        summary.put("l1Misses", totalL1Misses);
        summary.put("l1HitRate", totalReq > 0 ? (double) totalL1Hits / totalReq : 0.0);
        summary.put("l2Hits", totalL2Hits);
        summary.put("l2Misses", totalL2Misses);
        summary.put("overallCacheHitRate", totalReq > 0 ? (double) (totalL1Hits + totalL2Hits) / totalReq : 0.0);
        summary.put("caches", caches);
        return summary;
    }

    public Map<String, Object> getInvalidationMetrics() {
        List<Long> samples = new ArrayList<>(propagationSamplesUs);
        Collections.sort(samples);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("sampleCount", samples.size());
        if (samples.isEmpty()) {
            metrics.put("p50Ms", 0.0);
            metrics.put("p95Ms", 0.0);
            metrics.put("p99Ms", 0.0);
            metrics.put("maxMs", 0.0);
            return metrics;
        }
        metrics.put("p50Ms", percentileMs(samples, 0.50));
        metrics.put("p95Ms", percentileMs(samples, 0.95));
        metrics.put("p99Ms", percentileMs(samples, 0.99));
        metrics.put("maxMs", samples.get(samples.size() - 1) / 1000.0);
        return metrics;
    }

    public void resetStats() {
        cacheMap.values().forEach(TwoLevelCache::resetStats);
        propagationSamplesUs.clear();
    }

    private double percentileMs(List<Long> sortedUs, double p) {
        int idx = Math.min(sortedUs.size() - 1, Math.max(0, (int) Math.ceil(sortedUs.size() * p) - 1));
        return sortedUs.get(idx) / 1000.0;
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

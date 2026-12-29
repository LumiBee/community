package com.lumibee.hive.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import lombok.extern.log4j.Log4j2;
import org.springframework.cache.Cache;
import org.springframework.cache.interceptor.SimpleKey;
import org.springframework.cache.support.SimpleValueWrapper;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;

/**
 * L1 Caffeine 本地缓存 + L2 Redis 分布式缓存两级协同实现。
 * 统一 String Key 规范化，写/删严格按「L2 -> 本机 L1 -> 远端广播」执行。
 */
@Log4j2
public class TwoLevelCache implements Cache {

    private static final Object NULL_SENTINEL = new Object();
    private static final int DEFAULT_L1_MAX_SIZE = 500;
    private static final Duration DEFAULT_L1_TTL = Duration.ofSeconds(60);
    private static final Duration DEFAULT_NULL_L1_TTL = Duration.ofSeconds(15);

    private final String name;
    private final Cache l2Cache;
    private final com.github.benmanes.caffeine.cache.Cache<String, Object> l1Cache;
    private final BiConsumer<String, String> invalidationPublisher;
    private final LongAdder l2Hits = new LongAdder();
    private final LongAdder l2Misses = new LongAdder();

    public TwoLevelCache(String name, Cache l2Cache, BiConsumer<String, String> invalidationPublisher) {
        this(name, l2Cache, DEFAULT_L1_MAX_SIZE, DEFAULT_L1_TTL, invalidationPublisher);
    }

    public TwoLevelCache(
            String name,
            Cache l2Cache,
            int l1MaxSize,
            Duration l1Ttl,
            BiConsumer<String, String> invalidationPublisher) {
        this.name = name;
        this.l2Cache = l2Cache;
        this.invalidationPublisher = invalidationPublisher;
        long normalNanos = l1Ttl != null ? l1Ttl.toNanos() : DEFAULT_L1_TTL.toNanos();
        long nullNanos = Math.min(normalNanos, DEFAULT_NULL_L1_TTL.toNanos());
        this.l1Cache = Caffeine.newBuilder()
                .maximumSize(l1MaxSize)
                .recordStats()
                .expireAfter(new Expiry<String, Object>() {
                    @Override
                    public long expireAfterCreate(String key, Object value, long currentTime) {
                        return value == NULL_SENTINEL ? nullNanos : normalNanos;
                    }

                    @Override
                    public long expireAfterUpdate(String key, Object value, long currentTime, long currentDuration) {
                        return value == NULL_SENTINEL ? nullNanos : normalNanos;
                    }

                    @Override
                    public long expireAfterRead(String key, Object value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    static String normalizeKey(Object key) {
        if (key == null || SimpleKey.EMPTY.equals(key)) {
            return "";
        }
        return String.valueOf(key);
    }

    @Override
    public String getName() {
        return this.name;
    }

    @Override
    public Object getNativeCache() {
        return this.l1Cache;
    }

    @Override
    public ValueWrapper get(Object key) {
        String k = normalizeKey(key);
        Object local = l1Cache.getIfPresent(k);
        if (local != null) {
            return new SimpleValueWrapper(local == NULL_SENTINEL ? null : local);
        }

        ValueWrapper l2Wrapper = safeGetFromL2(key, k);
        if (l2Wrapper != null) {
            l2Hits.increment();
            putLocal(k, l2Wrapper.get());
            return l2Wrapper;
        }
        l2Misses.increment();
        return null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Class<T> type) {
        ValueWrapper wrapper = get(key);
        if (wrapper == null) {
            return null;
        }
        Object value = wrapper.get();
        if (value == null) {
            return null;
        }
        if (type != null && !type.isInstance(value)) {
            throw new IllegalStateException("Cached value is not of required type [" + type.getName() + "]: " + value);
        }
        return (T) value;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        ValueWrapper existing = get(key);
        if (existing != null) {
            return (T) existing.get();
        }
        try {
            T loaded = valueLoader.call();
            put(key, loaded);
            return loaded;
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ValueRetrievalException(key, valueLoader, ex);
        }
    }

    @Override
    public void put(Object key, Object value) {
        String k = normalizeKey(key);
        try {
            if (l2Cache != null) {
                l2Cache.put(key, value);
            }
        } catch (Exception e) {
            log.warn("写入 L2 Redis 缓存失败，仅更新本机 L1: cache={}, key={}, err={}", name, k, e.getMessage());
        }
        putLocal(k, value);
        publishExact(k);
    }

    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
        String k = normalizeKey(key);
        if (l2Cache != null) {
            ValueWrapper existing = l2Cache.putIfAbsent(key, value);
            if (existing != null) {
                putLocal(k, existing.get());
                return existing;
            }
        }
        putLocal(k, value);
        publishExact(k);
        return null;
    }

    @Override
    public void evict(Object key) {
        String k = normalizeKey(key);
        // 先删 L2，再删本机 L1，最后广播远端 L1，降低并发旧值回填窗口
        try {
            if (l2Cache != null) {
                l2Cache.evict(key);
            }
        } catch (Exception e) {
            log.warn("删除 L2 Redis 缓存失败: cache={}, key={}, err={}", name, k, e.getMessage());
        }
        evictLocal(k);
        publishExact(k);
    }

    @Override
    public boolean evictIfPresent(Object key) {
        String k = normalizeKey(key);
        boolean l2Evicted = false;
        try {
            if (l2Cache != null) {
                l2Evicted = l2Cache.evictIfPresent(key);
            }
        } catch (Exception e) {
            log.warn("按存在性删除 L2 Redis 缓存失败: cache={}, key={}, err={}", name, k, e.getMessage());
        }
        boolean localPresent = l1Cache.getIfPresent(k) != null;
        evictLocal(k);
        publishExact(k);
        return localPresent || l2Evicted;
    }

    @Override
    public void clear() {
        try {
            if (l2Cache != null) {
                l2Cache.clear();
            }
        } catch (Exception e) {
            log.warn("清空 L2 Redis 缓存失败: cache={}, err={}", name, e.getMessage());
        }
        clearLocal();
        if (invalidationPublisher != null) {
            invalidationPublisher.accept(name, "*");
        }
    }

    public void putLocal(Object key, Object value) {
        l1Cache.put(normalizeKey(key), value != null ? value : NULL_SENTINEL);
    }

    public void evictLocal(Object key) {
        l1Cache.invalidate(normalizeKey(key));
    }

    public void evictLocalByKeyPrefix(String keyPrefix) {
        if (keyPrefix == null || keyPrefix.isEmpty()) {
            clearLocal();
            return;
        }
        l1Cache.asMap().keySet().removeIf(k -> k.startsWith(keyPrefix));
    }

    public void clearLocal() {
        l1Cache.invalidateAll();
    }

    public long localSize() {
        return l1Cache.estimatedSize();
    }

    public Map<String, Object> getStatsSnapshot() {
        CacheStats stats = l1Cache.stats();
        long l1Hit = stats.hitCount();
        long l1Miss = stats.missCount();
        long l2Hit = l2Hits.sum();
        long l2Miss = l2Misses.sum();
        long total = l1Hit + l1Miss;
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("cache", name);
        snap.put("l1Hits", l1Hit);
        snap.put("l1Misses", l1Miss);
        snap.put("l1HitRate", total > 0 ? (double) l1Hit / total : 0.0);
        snap.put("l1EvictionCount", stats.evictionCount());
        snap.put("l1EstimatedSize", l1Cache.estimatedSize());
        snap.put("l2Hits", l2Hit);
        snap.put("l2Misses", l2Miss);
        snap.put("l2HitRate", (l2Hit + l2Miss) > 0 ? (double) l2Hit / (l2Hit + l2Miss) : 0.0);
        snap.put("overallCacheHitRate", total > 0 ? (double) (l1Hit + l2Hit) / total : 0.0);
        return snap;
    }

    public void resetStats() {
        l2Hits.reset();
        l2Misses.reset();
    }

    private void publishExact(String normalizedKey) {
        if (invalidationPublisher != null) {
            invalidationPublisher.accept(name, normalizedKey);
        }
    }

    private ValueWrapper safeGetFromL2(Object rawKey, String normalizedKey) {
        if (l2Cache == null) {
            return null;
        }
        try {
            ValueWrapper wrapper = l2Cache.get(rawKey);
            if (wrapper == null && rawKey != null && !(rawKey instanceof String)) {
                wrapper = l2Cache.get(normalizedKey);
            }
            return wrapper;
        } catch (Exception e) {
            log.warn("读取 L2 Redis 缓存失败，回退回源加载: cache={}, key={}, err={}", name, normalizedKey, e.getMessage());
            return null;
        }
    }
}

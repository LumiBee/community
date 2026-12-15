package com.lumibee.hive.cache;

import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.log4j.Log4j2;
import org.springframework.cache.Cache;
import org.springframework.cache.support.SimpleValueWrapper;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.function.BiConsumer;

/**
 * L1 Caffeine 本地缓存 + L2 Redis 分布式缓存两级协同实现。
 * 读路径先查本机 L1，未命中再查 L2 并回填；写/删路径同步更新本机 L1 并广播跨节点失效。
 */
@Log4j2
public class TwoLevelCache implements Cache {

    private static final Object NULL_SENTINEL = new Object();
    private static final int DEFAULT_L1_MAX_SIZE = 500;
    private static final Duration DEFAULT_L1_TTL = Duration.ofSeconds(60);

    private final String name;
    private final Cache l2Cache;
    private final com.github.benmanes.caffeine.cache.Cache<Object, Object> l1Cache;
    private final BiConsumer<String, String> invalidationPublisher;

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
        this.l1Cache = Caffeine.newBuilder()
                .maximumSize(l1MaxSize)
                .expireAfterWrite(l1Ttl)
                .build();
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
        Object local = l1Cache.getIfPresent(key);
        if (local != null) {
            return new SimpleValueWrapper(local == NULL_SENTINEL ? null : local);
        }

        ValueWrapper l2Wrapper = safeGetFromL2(key);
        if (l2Wrapper != null) {
            putLocal(key, l2Wrapper.get());
            return l2Wrapper;
        }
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
        try {
            if (l2Cache != null) {
                l2Cache.put(key, value);
            }
        } catch (Exception e) {
            log.warn("写入 L2 Redis 缓存失败，已降级仅更新 L1: cache={}, key={}, err={}", name, key, e.getMessage());
        }
        putLocal(key, value);
    }

    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
        if (l2Cache != null) {
            ValueWrapper existing = l2Cache.putIfAbsent(key, value);
            if (existing != null) {
                putLocal(key, existing.get());
                return existing;
            }
        }
        putLocal(key, value);
        return null;
    }

    @Override
    public void evict(Object key) {
        evictLocal(key);
        try {
            if (l2Cache != null) {
                l2Cache.evict(key);
            }
        } catch (Exception e) {
            log.warn("删除 L2 Redis 缓存失败: cache={}, key={}, err={}", name, key, e.getMessage());
        }
        if (invalidationPublisher != null) {
            invalidationPublisher.accept(name, String.valueOf(key));
        }
    }

    @Override
    public boolean evictIfPresent(Object key) {
        boolean localPresent = l1Cache.getIfPresent(key) != null;
        evictLocal(key);
        boolean l2Evicted = false;
        try {
            if (l2Cache != null) {
                l2Evicted = l2Cache.evictIfPresent(key);
            }
        } catch (Exception e) {
            log.warn("按存在性删除 L2 Redis 缓存失败: cache={}, key={}, err={}", name, key, e.getMessage());
        }
        if (invalidationPublisher != null) {
            invalidationPublisher.accept(name, String.valueOf(key));
        }
        return localPresent || l2Evicted;
    }

    @Override
    public void clear() {
        clearLocal();
        try {
            if (l2Cache != null) {
                l2Cache.clear();
            }
        } catch (Exception e) {
            log.warn("清空 L2 Redis 缓存失败: cache={}, err={}", name, e.getMessage());
        }
        if (invalidationPublisher != null) {
            invalidationPublisher.accept(name, "*");
        }
    }

    public void putLocal(Object key, Object value) {
        l1Cache.put(key, value != null ? value : NULL_SENTINEL);
    }

    public void evictLocal(Object key) {
        l1Cache.invalidate(key);
    }

    public void clearLocal() {
        l1Cache.invalidateAll();
    }

    public long localSize() {
        return l1Cache.estimatedSize();
    }

    private ValueWrapper safeGetFromL2(Object key) {
        if (l2Cache == null) {
            return null;
        }
        try {
            return l2Cache.get(key);
        } catch (Exception e) {
            log.warn("读取 L2 Redis 缓存失败，回退数据源: cache={}, key={}, err={}", name, key, e.getMessage());
            return null;
        }
    }
}

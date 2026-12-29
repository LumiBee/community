package com.lumibee.hive.config;

import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.lang.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 每次写入动态施加 ±15% 随机抖动 TTL 的 RedisCacheWriter 装饰器，防止集中过期雪崩。
 * 对空值占位符（NullValue JSON）强制缩短为 45~75s。
 */
public class JitteredRedisCacheWriter implements RedisCacheWriter {

    private final RedisCacheWriter delegate;

    public JitteredRedisCacheWriter(RedisCacheWriter delegate) {
        this.delegate = delegate;
    }

    private Duration jitterTtl(@Nullable byte[] value, @Nullable Duration ttl) {
        if (value != null) {
            String preview = new String(value, 0, Math.min(value.length, 48), StandardCharsets.UTF_8);
            if ("null".equals(preview.trim()) || preview.contains("NullValue")) {
                return Duration.ofSeconds(ThreadLocalRandom.current().nextLong(45, 76));
            }
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return ttl;
        }
        long baseSeconds = ttl.getSeconds();
        if (baseSeconds < 10) {
            return ttl;
        }
        double factor = ThreadLocalRandom.current().nextDouble(0.85, 1.15);
        long jittered = Math.max(30L, Math.round(baseSeconds * factor));
        return Duration.ofSeconds(jittered);
    }

    @Override
    public void put(String name, byte[] key, byte[] value, @Nullable Duration ttl) {
        delegate.put(name, key, value, jitterTtl(value, ttl));
    }

    @Override
    public CompletableFuture<Void> store(String name, byte[] key, byte[] value, @Nullable Duration ttl) {
        return delegate.store(name, key, value, jitterTtl(value, ttl));
    }

    @Override
    @Nullable
    public byte[] get(String name, byte[] key) {
        return delegate.get(name, key);
    }

    @Override
    public CompletableFuture<byte[]> retrieve(String name, byte[] key, @Nullable Duration ttl) {
        return delegate.retrieve(name, key, ttl);
    }

    @Override
    @Nullable
    public byte[] putIfAbsent(String name, byte[] key, byte[] value, @Nullable Duration ttl) {
        return delegate.putIfAbsent(name, key, value, jitterTtl(value, ttl));
    }

    @Override
    public void remove(String name, byte[] key) {
        delegate.remove(name, key);
    }

    @Override
    public void clean(String name, byte[] pattern) {
        delegate.clean(name, pattern);
    }

    @Override
    public org.springframework.data.redis.cache.CacheStatistics getCacheStatistics(String cacheName) {
        return delegate.getCacheStatistics(cacheName);
    }

    @Override
    public void clearStatistics(String name) {
        delegate.clearStatistics(name);
    }

    @Override
    public RedisCacheWriter withStatisticsCollector(
            org.springframework.data.redis.cache.CacheStatisticsCollector cacheStatisticsCollector) {
        return new JitteredRedisCacheWriter(delegate.withStatisticsCollector(cacheStatisticsCollector));
    }
}

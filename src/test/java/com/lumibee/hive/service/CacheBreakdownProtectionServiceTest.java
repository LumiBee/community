package com.lumibee.hive.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.lumibee.hive.utils.DistributedLockUtil;

@ExtendWith(MockitoExtension.class)
class CacheBreakdownProtectionServiceTest {

    @Mock
    private DistributedLockUtil distributedLockUtil;

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private CacheManager cacheManager;

    @InjectMocks
    private CacheBreakdownProtectionService protectionService;

    @Test
    void cacheHitShouldReturnImmediatelyWithoutAcquiringLock() {
        Cache cache = mock(Cache.class);
        when(cacheManager.getCache("articles")).thenReturn(cache);
        when(cache.get("slug-1", Object.class)).thenReturn("cached-article");

        String result = protectionService.getWithBreakdownProtection("articles", "slug-1", () -> "db-article");

        assertEquals("cached-article", result);
        verify(distributedLockUtil, never()).executeWithLock(any(), any(Supplier.class), anyLong(), anyLong());
    }

    @Test
    void nullCacheHitShouldShortCircuitDatabaseCall() {
        Cache cache = mock(Cache.class);
        when(cacheManager.getCache("articles")).thenReturn(cache);
        when(cache.get("missing-key", Object.class)).thenReturn(null);
        when(redisTemplate.hasKey("null:articles:missing-key")).thenReturn(true);

        String result = protectionService.getWithBreakdownProtection("articles", "missing-key", () -> "should-not-run");

        assertNull(result);
        verify(distributedLockUtil, never()).executeWithLock(any(), any(Supplier.class), anyLong(), anyLong());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cacheMissShouldLoadFromDbUnderLockAndPopulateCache() {
        Cache cache = mock(Cache.class);
        when(cacheManager.getCache("articles")).thenReturn(cache);
        when(cache.get("slug-2", Object.class)).thenReturn(null);
        when(redisTemplate.hasKey("null:articles:slug-2")).thenReturn(false);
        when(distributedLockUtil.executeWithLock(eq("lock:cache:articles:slug-2"), any(Supplier.class), anyLong(), anyLong()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        String result = protectionService.getWithBreakdownProtection("articles", "slug-2", () -> "fresh-from-db");

        assertEquals("fresh-from-db", result);
        verify(cache).put("slug-2", "fresh-from-db");
    }

    @Test
    @SuppressWarnings("unchecked")
    void dbReturningNullShouldWriteNullSentinelToRedis() {
        Cache cache = mock(Cache.class);
        ValueOperations<String, Object> valueOps = mock(ValueOperations.class);
        when(cacheManager.getCache("articles")).thenReturn(cache);
        when(cache.get("ghost", Object.class)).thenReturn(null);
        when(redisTemplate.hasKey("null:articles:ghost")).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(distributedLockUtil.executeWithLock(eq("lock:cache:articles:ghost"), any(Supplier.class), anyLong(), anyLong()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        String result = protectionService.getWithBreakdownProtection("articles", "ghost", () -> null);

        assertNull(result);
        verify(valueOps).set(eq("null:articles:ghost"), eq("null"), eq(60L), eq(TimeUnit.SECONDS));
    }

    @Test
    @SuppressWarnings("unchecked")
    void customTtlWritesDirectlyToRedisWithSpecifiedDuration() {
        Cache cache = mock(Cache.class);
        ValueOperations<String, Object> valueOps = mock(ValueOperations.class);
        when(cacheManager.getCache("articles::detail")).thenReturn(cache);
        when(cache.get("slug-ttl", Object.class)).thenReturn(null);
        when(redisTemplate.hasKey("null:articles::detail:slug-ttl")).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(distributedLockUtil.executeWithLock(
                eq("lock:cache:articles::detail:slug-ttl"), any(Supplier.class), anyLong(), anyLong()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        Duration customTtl = Duration.ofMinutes(15);
        String result = protectionService.getWithBreakdownProtection(
                "articles::detail", "slug-ttl", () -> "fresh-with-ttl", customTtl);

        assertEquals("fresh-with-ttl", result);
        verify(valueOps).set("hive::articles::detail::slug-ttl", "fresh-with-ttl", customTtl);
    }
}

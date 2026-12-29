package com.lumibee.hive.service;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.support.NoOpCacheManager;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import com.lumibee.hive.cache.TwoLevelCache;
import com.lumibee.hive.utils.DistributedLockUtil;

import lombok.extern.log4j.Log4j2;

/**
 * 缓存击穿防护服务
 */
@Service
@Log4j2
public class CacheBreakdownProtectionService {

    @Autowired
    private DistributedLockUtil distributedLockUtil;

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private CacheManager cacheManager;

    /**
     * 缓存空结果的TTL（秒）
     */
    private static final long NULL_CACHE_TTL = 60;

    @org.springframework.beans.factory.annotation.Value("${hive.cache.breakdown-lock.enabled:true}")
    private boolean breakdownLockEnabled = true;

    private static final long LOCK_WAIT_TIME = 10;
    private static final long LOCK_LEASE_TIME = -1;

    /**
     * 获取缓存数据，防止缓存击穿
     * 使用Spring Cache注解保持Redis存储格式不变
     * 
     * @param cacheName 缓存名称
     * @param key 缓存键
     * @param dataLoader 数据加载器
     * @param <T> 数据类型
     * @return 缓存数据
     */
    public <T> T getWithBreakdownProtection(String cacheName, String key, DataLoader<T> dataLoader) {
        return getWithBreakdownProtection(cacheName, key, dataLoader, null);
    }

    /**
     * 获取缓存数据，防止缓存击穿（带TTL）
     * 使用Spring Cache注解保持Redis存储格式不变
     * 
     * @param cacheName 缓存名称
     * @param key 缓存键
     * @param dataLoader 数据加载器
     * @param ttl 缓存TTL
     * @param <T> 数据类型
     * @return 缓存数据
     */
    public <T> T getWithBreakdownProtection(String cacheName, String key, DataLoader<T> dataLoader, Duration ttl) {
        if (cacheManager instanceof NoOpCacheManager) {
            try {
                return dataLoader.load();
            } catch (Exception e) {
                log.error("无缓存模式加载数据失败: cacheName={}, key={}", cacheName, key, e);
                throw new RuntimeException("数据加载失败", e);
            }
        }

        // 1. 尝试从Spring Cache获取
        T cachedData = getFromSpringCache(cacheName, key);
        if (cachedData != null) {
            log.debug("从Spring Cache获取数据成功: cacheName={}, key={}", cacheName, key);
            return cachedData;
        }

        // 2. 检查是否为空结果缓存（按 cacheName 隔离命名空间）
        if (isNullCached(cacheName, key)) {
            log.debug("检测到空结果缓存，返回null: cacheName={}, key={}", cacheName, key);
            return null;
        }

        if (!breakdownLockEnabled) {
            try {
                T data = dataLoader.load();
                if (data != null) {
                    putToSpringCache(cacheName, key, data);
                } else {
                    cacheNullResult(cacheName, key);
                }
                return data;
            } catch (Exception e) {
                log.error("无锁模式加载数据失败: cacheName={}, key={}", cacheName, key, e);
                throw new RuntimeException("数据加载失败", e);
            }
        }

        // 3. 使用分布式锁重建缓存（leaseTime = -1 启用 Redisson Watchdog 自动续期）
        String lockKey = "lock:cache:" + cacheName + ":" + key;
        
        return distributedLockUtil.executeWithLock(lockKey, () -> {
            T doubleCheckData = getFromSpringCache(cacheName, key);
            if (doubleCheckData != null) {
                return doubleCheckData;
            }
            if (isNullCached(cacheName, key)) {
                return null;
            }

            try {
                // 4. 从数据源加载数据
                log.debug("开始从数据源加载数据: cacheName={}, key={}", cacheName, key);
                T data = dataLoader.load();
                
                if (data != null) {
                    if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
                        String redisKey = "hive::" + cacheName + "::" + key;
                        redisTemplate.opsForValue().set(redisKey, data, ttl);
                        if (cacheManager != null && cacheManager.getCache(cacheName) instanceof TwoLevelCache twoLevel) {
                            twoLevel.putLocal(key, data);
                        }
                    } else {
                        // 使用Spring Cache存入缓存，保持默认分层TTL策略
                        putToSpringCache(cacheName, key, data);
                    }
                    log.debug("数据加载并缓存成功: cacheName={}, key={}", cacheName, key);
                    return data;
                } else {
                    // 6. 缓存空结果，防止缓存穿透
                    cacheNullResult(cacheName, key);
                    log.debug("数据为空，缓存空结果: key={}", key);
                    return null;
                }
            } catch (Exception e) {
                log.error("从数据源加载数据失败: cacheName={}, key={}", cacheName, key, e);
                throw new RuntimeException("数据加载失败", e);
            }
        }, LOCK_WAIT_TIME, LOCK_LEASE_TIME);
    }

    /**
     * 从Spring Cache获取数据
     */
    @SuppressWarnings("unchecked")
    private <T> T getFromSpringCache(String cacheName, String key) {
        try {
            Cache cache = cacheManager.getCache(cacheName);
            if (cache == null) {
                return null;
            }
            return (T) cache.get(key, Object.class);
        } catch (Exception e) {
            log.warn("从Spring Cache获取数据失败: cacheName={}, key={}", cacheName, key, e);
            return null;
        }
    }

    /**
     * 将数据存入Spring Cache
     */
    private <T> void putToSpringCache(String cacheName, String key, T data) {
        try {
            Cache cache = cacheManager.getCache(cacheName);
            if (cache != null) {
                cache.put(key, data);
            }
        } catch (Exception e) {
            log.warn("存入Spring Cache失败: cacheName={}, key={}", cacheName, key, e);
        }
    }

    /**
     * 检查是否为空结果缓存
     */
    private String buildNullCacheKey(String cacheName, String key) {
        return "null:" + cacheName + ":" + key;
    }

    private boolean isNullCached(String cacheName, String key) {
        try {
            String nullKey = buildNullCacheKey(cacheName, key);
            return Boolean.TRUE.equals(redisTemplate.hasKey(nullKey));
        } catch (Exception e) {
            log.warn("检查空结果缓存失败: cacheName={}, key={}", cacheName, key, e);
            return false;
        }
    }

    /**
     * 缓存空结果
     */
    private void cacheNullResult(String cacheName, String key) {
        try {
            String nullKey = buildNullCacheKey(cacheName, key);
            redisTemplate.opsForValue().set(nullKey, "null", NULL_CACHE_TTL, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("缓存空结果失败: cacheName={}, key={}", cacheName, key, e);
        }
    }

    /**
     * 清除缓存
     */
    public void evictCache(String cacheName, String key) {
        try {
            Cache cache = cacheManager.getCache(cacheName);
            if (cache != null) {
                cache.evict(key);
            }
            // 同时清除空结果缓存
            String nullKey = buildNullCacheKey(cacheName, key);
            redisTemplate.delete(nullKey);
            log.debug("清除缓存成功: cacheName={}, key={}", cacheName, key);
        } catch (Exception e) {
            log.warn("清除缓存失败: cacheName={}, key={}", cacheName, key, e);
        }
    }

    /**
     * 清除所有缓存
     */
    public void evictAllCache(String cacheName) {
        try {
            Cache cache = cacheManager.getCache(cacheName);
            if (cache != null) {
                cache.clear();
            }
            log.debug("清除所有缓存成功: cacheName={}", cacheName);
        } catch (Exception e) {
            log.warn("清除所有缓存失败: cacheName={}", cacheName, e);
        }
    }

    /**
     * 数据加载器接口
     */
    @FunctionalInterface
    public interface DataLoader<T> {
        T load() throws Exception;
    }
}

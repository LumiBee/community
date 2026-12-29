package com.lumibee.hive.config;

import com.lumibee.hive.utils.RedisScanUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.Data;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

@Configuration
@EnableScheduling
@Log4j2
@Data
public class CacheMonitoringConfig {

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    private final Counter cacheHits;
    private final Counter cacheMisses;
    private final Timer cacheOperationTimer;

    private final AtomicLong redisHealth = new AtomicLong(1);
    private final AtomicLong redisMemoryUsed = new AtomicLong(0);
    private final AtomicLong redisMemoryMax = new AtomicLong(0);
    private final AtomicLong cacheKeysCount = new AtomicLong(0);
    private final AtomicLong redisCommandsTotal = new AtomicLong(0);
    private final AtomicLong redisKeyspaceHits = new AtomicLong(0);
    private final AtomicLong redisKeyspaceMisses = new AtomicLong(0);

    public CacheMonitoringConfig(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;

        this.cacheHits = Counter.builder("cache.hits")
                .description("缓存命中次数")
                .tag("type", "redis")
                .register(meterRegistry);

        this.cacheMisses = Counter.builder("cache.misses")
                .description("缓存未命中次数")
                .tag("type", "redis")
                .register(meterRegistry);

        this.cacheOperationTimer = Timer.builder("cache.operation.duration")
                .description("缓存操作耗时")
                .tag("type", "redis")
                .register(meterRegistry);

        Gauge.builder("redis.health", redisHealth, AtomicLong::get).register(meterRegistry);
        Gauge.builder("redis.memory.used", redisMemoryUsed, AtomicLong::get).register(meterRegistry);
        Gauge.builder("redis.memory.max", redisMemoryMax, AtomicLong::get).register(meterRegistry);
        Gauge.builder("cache.keys.count", cacheKeysCount, AtomicLong::get).register(meterRegistry);
        Gauge.builder("redis.commands.total", redisCommandsTotal, AtomicLong::get).register(meterRegistry);
        Gauge.builder("redis.keyspace.hits", redisKeyspaceHits, AtomicLong::get).register(meterRegistry);
        Gauge.builder("redis.keyspace.misses", redisKeyspaceMisses, AtomicLong::get).register(meterRegistry);
    }

    public void recordCacheHit() {
        cacheHits.increment();
    }

    public void recordCacheMiss() {
        cacheMisses.increment();
    }

    public Timer.Sample startTimer() {
        return Timer.start(meterRegistry);
    }

    public void recordTimer(Timer.Sample sample) {
        sample.stop(cacheOperationTimer);
    }

    @Scheduled(fixedRate = 300000)
    public void checkRedisHealth() {
        try {
            redisTemplate.opsForValue().get("health_check");
            redisHealth.set(1);
        } catch (Exception e) {
            redisHealth.set(0);
            log.error("Redis 健康检查失败: {}", e.getMessage());
        }
    }

    @Scheduled(fixedRate = 600000)
    public void monitorCacheCapacity() {
        try {
            Properties info = redisTemplate.execute((RedisCallback<Properties>) conn -> conn.serverCommands().info("memory"));
            if (info != null) {
                String usedMemory = info.getProperty("used_memory");
                String maxMemory = info.getProperty("maxmemory");
                if (usedMemory != null) {
                    redisMemoryUsed.set(Long.parseLong(usedMemory));
                }
                if (maxMemory != null && !"0".equals(maxMemory)) {
                    redisMemoryMax.set(Long.parseLong(maxMemory));
                }
            }
            Set<String> keys = RedisScanUtil.scanKeys(redisTemplate, "hive::*");
            cacheKeysCount.set(keys != null ? keys.size() : 0);
        } catch (Exception e) {
            log.error("缓存容量监控失败", e);
        }
    }

    @Scheduled(fixedRate = 3000000)
    public void monitorCachePerformance() {
        try {
            Properties info = redisTemplate.execute((RedisCallback<Properties>) conn -> conn.serverCommands().info("stats"));
            if (info != null) {
                String totalCommands = info.getProperty("total_commands_processed");
                String keyspaceHits = info.getProperty("keyspace_hits");
                String keyspaceMisses = info.getProperty("keyspace_misses");
                if (totalCommands != null) {
                    redisCommandsTotal.set(Long.parseLong(totalCommands));
                }
                if (keyspaceHits != null) {
                    redisKeyspaceHits.set(Long.parseLong(keyspaceHits));
                }
                if (keyspaceMisses != null) {
                    redisKeyspaceMisses.set(Long.parseLong(keyspaceMisses));
                }
            }
        } catch (Exception e) {
            log.error("缓存性能监控失败", e);
        }
    }
}

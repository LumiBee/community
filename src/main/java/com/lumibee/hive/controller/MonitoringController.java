package com.lumibee.hive.controller;

import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.HealthComponent;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.lumibee.hive.cache.TwoLevelCacheManager;
import com.lumibee.hive.rag.RagObservabilityService;
import com.lumibee.hive.service.DataWarmupService;
import com.lumibee.hive.service.RagOrphanReconciler;
import com.lumibee.hive.service.RedisClearCacheService;
import com.lumibee.hive.service.RedisMonitoringService;
import com.lumibee.hive.service.SyncOutboxDispatcher;
import org.springframework.cache.CacheManager;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import lombok.extern.log4j.Log4j2;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/monitoring")
@Log4j2
@Tag(name = "监控管理", description = "系统监控相关的 API 接口")
public class MonitoringController {

    @Autowired
    private RedisMonitoringService redisMonitoringService;

    @Autowired
    private RedisClearCacheService redisClearCacheService;

    @Autowired
    private DataWarmupService dataWarmupService;

    @Autowired
    private HealthEndpoint healthEndpoint;

    @Autowired(required = false)
    private RagObservabilityService ragObservabilityService;

    @Autowired(required = false)
    private CacheManager cacheManager;

    @Autowired(required = false)
    private SyncOutboxDispatcher syncOutboxDispatcher;

    @Autowired(required = false)
    private RagOrphanReconciler ragOrphanReconciler;

    @GetMapping("/cache/stats")
    @Operation(summary = "获取缓存统计信息", description = "获取缓存的命中率、Redis状态等统计信息")
    public ResponseEntity<Map<String, Object>> getCacheStats() {
        Map<String, Object> stats = new HashMap<>(redisMonitoringService.getCacheStats());
        if (cacheManager instanceof TwoLevelCacheManager twoLevel) {
            stats.put("twoLevelBreakdown", twoLevel.getBreakdownStats());
            stats.put("invalidationMetrics", twoLevel.getInvalidationMetrics());
        }
        return ResponseEntity.ok(stats);
    }

    @PostMapping("/cache/stats/reset")
    @Operation(summary = "重置二级缓存采样统计")
    public ResponseEntity<Map<String, Object>> resetCacheStats() {
        if (cacheManager instanceof TwoLevelCacheManager twoLevel) {
            twoLevel.resetStats();
        }
        return ResponseEntity.ok(Map.of("success", true, "message", "二级缓存统计已重置"));
    }

    @GetMapping("/cache/invalidation-metrics")
    @Operation(summary = "获取跨节点失效广播传播延迟指标")
    public ResponseEntity<Map<String, Object>> getInvalidationMetrics() {
        if (cacheManager instanceof TwoLevelCacheManager twoLevel) {
            return ResponseEntity.ok(twoLevel.getInvalidationMetrics());
        }
        return ResponseEntity.ok(Map.of("sampleCount", 0));
    }

    @GetMapping("/outbox/dead")
    @Operation(summary = "查询 Outbox 死信事件")
    public ResponseEntity<?> listDeadOutboxEvents(@RequestParam(name = "limit", defaultValue = "20") int limit) {
        if (syncOutboxDispatcher == null) {
            return ResponseEntity.ok(java.util.List.of());
        }
        return ResponseEntity.ok(syncOutboxDispatcher.listDeadEvents(limit));
    }

    @PostMapping("/outbox/{id}/replay")
    @Operation(summary = "重放指定 Outbox 事件")
    public ResponseEntity<Map<String, Object>> replayOutboxEvent(@PathVariable("id") long id) {
        boolean ok = syncOutboxDispatcher != null && syncOutboxDispatcher.replayEvent(id);
        return ok
                ? ResponseEntity.ok(Map.of("success", true, "id", id))
                : ResponseEntity.notFound().build();
    }

    @GetMapping("/health")
    @Operation(summary = "获取系统健康状态")
    public ResponseEntity<Map<String, Object>> getHealth() {
        HealthComponent health = healthEndpoint.health();
        Map<String, Object> healthMap = new HashMap<>();
        healthMap.put("status", health.getStatus());
        healthMap.put("details", health);
        return ResponseEntity.ok(healthMap);
    }
    
    @GetMapping("/metrics/summary")
    @Operation(summary = "获取监控指标摘要")
    public ResponseEntity<Map<String, Object>> getMetricsSummary() {
        Map<String, Object> summary = new HashMap<>();
        
        // 获取缓存统计
        Map<String, Object> cacheStats = redisMonitoringService.getCacheStats();
        summary.put("cache", cacheStats);
        if (ragObservabilityService != null) {
            summary.put("rag", ragObservabilityService.getMetricsSummary());
        }
        
        // 添加时间戳
        summary.put("timestamp", System.currentTimeMillis());
        summary.put("application", "hive");
        
        return ResponseEntity.ok(summary);
    }
    
    @PostMapping("/cache/clear")
    @Operation(summary = "清除所有缓存", description = "手动清除所有缓存，用于调试和紧急情况")
    public ResponseEntity<Map<String, Object>> clearAllCaches() {
        Map<String, Object> result = new HashMap<>();
        try {
            redisClearCacheService.clearAllCaches();
            result.put("success", true);
            result.put("message", "所有缓存已清除");
            result.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("清除所有缓存失败", e);
            result.put("success", false);
            result.put("message", "清除缓存失败，请稍后重试");
            result.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.internalServerError().body(result);
        }
    }
    
    @PostMapping("/cache/clear/homepage")
    @Operation(summary = "清除首页缓存", description = "手动清除首页文章缓存")
    public ResponseEntity<Map<String, Object>> clearHomepageCache() {
        Map<String, Object> result = new HashMap<>();
        try {
            redisClearCacheService.clearHomepageArticleCaches();
            result.put("success", true);
            result.put("message", "首页缓存已清除");
            result.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("清除首页缓存失败", e);
            result.put("success", false);
            result.put("message", "清除首页缓存失败，请稍后重试");
            result.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.internalServerError().body(result);
        }
    }
    
    @PostMapping("/cache/clear-and-warmup")
    @Operation(summary = "清除所有缓存并重新预热", description = "清除所有缓存并重新预热数据，用于调试和紧急情况")
    public ResponseEntity<Map<String, Object>> clearAndWarmupCaches() {
        Map<String, Object> result = new HashMap<>();
        try {
            dataWarmupService.clearAndWarmupAllCaches();
            result.put("success", true);
            result.put("message", "缓存已清除并重新预热完成");
            result.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("清除缓存并预热失败", e);
            result.put("success", false);
            result.put("message", "清除缓存并预热失败，请稍后重试");
            result.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.internalServerError().body(result);
        }
    }

    @PostMapping("/rag/reconcile-orphans")
    @Operation(summary = "执行孤儿知识库数据对账", description = "扫描并清理已删除或退回草稿文章残留的向量切片、父块与图谱边")
    public ResponseEntity<Map<String, Object>> reconcileOrphanedKnowledge() {
        if (ragOrphanReconciler == null) {
            return ResponseEntity.ok(Map.of("success", false, "message", "对账服务未启用"));
        }
        RagOrphanReconciler.ReconcileReport report = ragOrphanReconciler.reconcileOrphanedArticleKnowledge();
        Map<String, Object> result = new HashMap<>();
        result.put("success", true);
        result.put("report", report);
        result.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(result);
    }
}

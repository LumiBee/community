package com.lumibee.hive.rag;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * LLMOps 全链路可观测性服务：
 * 1. 向 Micrometer / Prometheus 注册检索延迟、TTFT 首字延迟、生成耗时、缓存命中与拒答/反馈指标
 * 2. 维护内存滑动窗口统计摘要，供 MonitoringController 与 RAG 控制台实时展示 P95 延迟与满意度
 */
@Service
@Log4j2
public class RagObservabilityService {

    private static final int LATENCY_WINDOW_SIZE = 200;

    private final ObjectProvider<MeterRegistry> meterRegistryProvider;

    private final LongAdder totalRetrievals = new LongAdder();
    private final LongAdder cacheHits = new LongAdder();
    private final LongAdder rerankAppliedCount = new LongAdder();
    private final LongAdder graphExpandedCount = new LongAdder();
    private final LongAdder refusalCount = new LongAdder();
    private final LongAdder retrievalLatencySumMs = new LongAdder();
    private final LongAdder ttftCount = new LongAdder();
    private final LongAdder ttftSumMs = new LongAdder();
    private final LongAdder feedbackUp = new LongAdder();
    private final LongAdder feedbackDown = new LongAdder();

    private final Deque<Long> recentRetrievalLatencies = new ConcurrentLinkedDeque<>();

    public RagObservabilityService(ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.meterRegistryProvider = meterRegistryProvider;
    }

    public void recordRetrieval(HybridRagRetriever.RetrievalResult result) {
        if (result == null) {
            return;
        }
        totalRetrievals.increment();
        if (result.isCacheHit()) {
            cacheHits.increment();
        }
        if (result.isRerankApplied()) {
            rerankAppliedCount.increment();
        }
        boolean hasHit = result.getDocuments() != null && !result.getDocuments().isEmpty();
        if (!hasHit) {
            refusalCount.increment();
        }
        if (hasHit && result.getDocuments().stream()
                .anyMatch(d -> Boolean.TRUE.equals(d.getMetadata().get("graph_hop")))) {
            graphExpandedCount.increment();
        }

        long latencyMs = Math.max(1L, result.getLatencyMs());
        retrievalLatencySumMs.add(latencyMs);
        recentRetrievalLatencies.addLast(latencyMs);
        while (recentRetrievalLatencies.size() > LATENCY_WINDOW_SIZE) {
            recentRetrievalLatencies.pollFirst();
        }

        MeterRegistry registry = meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null;
        if (registry != null) {
            String mode = safeTag(result.getMode());
            String route = safeTag(result.getRouteType());
            Timer.builder("rag.retrieval.duration")
                    .description("RAG retrieval latency")
                    .tag("mode", mode)
                    .tag("route", route)
                    .tag("cache_hit", String.valueOf(result.isCacheHit()))
                    .register(registry)
                    .record(latencyMs, TimeUnit.MILLISECONDS);

            Counter.builder("rag.retrieval.requests")
                    .description("RAG retrieval requests count")
                    .tag("mode", mode)
                    .tag("route", route)
                    .tag("hit", String.valueOf(hasHit))
                    .register(registry)
                    .increment();

            if (!hasHit) {
                Counter.builder("rag.generation.refusals")
                        .description("RAG out-of-domain or empty-context refusals")
                        .tag("mode", mode)
                        .register(registry)
                        .increment();
            }
        }
    }

    public void recordGenerationTtft(long ttftMs, String mode) {
        long safeMs = Math.max(1L, ttftMs);
        ttftCount.increment();
        ttftSumMs.add(safeMs);

        MeterRegistry registry = meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null;
        if (registry != null) {
            Timer.builder("rag.generation.ttft")
                    .description("RAG answer time to first token")
                    .tag("mode", safeTag(mode))
                    .register(registry)
                    .record(safeMs, TimeUnit.MILLISECONDS);
        }
    }

    public void recordGenerationDuration(long durationMs, String mode) {
        long safeMs = Math.max(1L, durationMs);
        MeterRegistry registry = meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null;
        if (registry != null) {
            Timer.builder("rag.generation.duration")
                    .description("RAG answer total generation duration")
                    .tag("mode", safeTag(mode))
                    .register(registry)
                    .record(safeMs, TimeUnit.MILLISECONDS);
        }
    }

    public void recordFeedback(Long userId, String conversationId, Integer messageIndex, String rating, String comment) {
        String norm = rating != null ? rating.trim().toLowerCase(Locale.ROOT) : "";
        if (!"up".equals(norm) && !"down".equals(norm)) {
            throw new IllegalArgumentException("rating 仅支持 up 或 down");
        }
        if ("up".equals(norm)) {
            feedbackUp.increment();
        } else {
            feedbackDown.increment();
        }
        log.info("收到 RAG 用户反馈: userId={}, convId={}, msgIdx={}, rating={}, comment={}",
                userId, conversationId, messageIndex, norm, comment);

        MeterRegistry registry = meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null;
        if (registry != null) {
            Counter.builder("rag.feedback")
                    .description("RAG user feedback ratings")
                    .tag("rating", norm)
                    .register(registry)
                    .increment();
        }
    }

    public Map<String, Object> getMetricsSummary() {
        long total = totalRetrievals.sum();
        long hits = cacheHits.sum();
        long reranks = rerankAppliedCount.sum();
        long graphs = graphExpandedCount.sum();
        long refusals = refusalCount.sum();
        long ttfts = ttftCount.sum();
        long ups = feedbackUp.sum();
        long downs = feedbackDown.sum();
        long totalFeedback = ups + downs;

        double avgRetrievalMs = total > 0 ? round1((double) retrievalLatencySumMs.sum() / total) : 0.0;
        long p95RetrievalMs = computeP95(recentRetrievalLatencies);
        double cacheHitRate = total > 0 ? round4((double) hits / total) : 0.0;
        double refusalRate = total > 0 ? round4((double) refusals / total) : 0.0;
        double avgTtftMs = ttfts > 0 ? round1((double) ttftSumMs.sum() / ttfts) : 0.0;
        double satisfactionRate = totalFeedback > 0 ? round4((double) ups / totalFeedback) : 1.0;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalRetrievals", total);
        summary.put("cacheHits", hits);
        summary.put("cacheHitRate", cacheHitRate);
        summary.put("rerankAppliedCount", reranks);
        summary.put("graphExpandedCount", graphs);
        summary.put("refusalCount", refusals);
        summary.put("refusalRate", refusalRate);
        summary.put("avgRetrievalMs", avgRetrievalMs);
        summary.put("p95RetrievalMs", p95RetrievalMs);
        summary.put("avgTtftMs", avgTtftMs);
        summary.put("feedbackUp", ups);
        summary.put("feedbackDown", downs);
        summary.put("satisfactionRate", satisfactionRate);
        return summary;
    }

    private long computeP95(Deque<Long> samples) {
        List<Long> sorted = new ArrayList<>(samples);
        if (sorted.isEmpty()) {
            return 0L;
        }
        Collections.sort(sorted);
        int idx = (int) Math.min(sorted.size() - 1, Math.floor(sorted.size() * 0.95));
        return sorted.get(idx);
    }

    private String safeTag(String value) {
        return (value == null || value.isBlank()) ? "unknown" : value.trim().toLowerCase(Locale.ROOT);
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}

package com.lumibee.hive.rag;

import com.lumibee.hive.mapper.RagFeedbackMapper;
import com.lumibee.hive.model.RagFeedback;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagObservabilityServiceTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    void tracksMicrometerMetricsAndComputesSummaryStats() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RagObservabilityService obs = new RagObservabilityService(providerOf(registry));

        obs.recordRetrieval(HybridRagRetriever.RetrievalResult.builder()
                .mode("advanced")
                .routeType("SEMANTIC_COMPLEX")
                .cacheHit(false)
                .rerankApplied(true)
                .latencyMs(120L)
                .documents(List.of(new Document("d1", "text", Map.of("graph_hop", true))))
                .build());

        obs.recordRetrieval(HybridRagRetriever.RetrievalResult.builder()
                .mode("advanced")
                .routeType("EXACT_TERM")
                .cacheHit(true)
                .rerankApplied(false)
                .latencyMs(12L)
                .documents(List.of())
                .build());

        obs.recordGenerationTtft(210L, "advanced");
        obs.recordGenerationDuration(950L, "advanced");
        obs.recordFeedback(1L, "conv-1", 1, "up", "");
        obs.recordFeedback(1L, "conv-1", 2, "up", "");
        obs.recordFeedback(1L, "conv-1", 3, "down", "missing detail");

        assertThrows(IllegalArgumentException.class,
                () -> obs.recordFeedback(1L, "conv-1", 4, "invalid", ""));

        Map<String, Object> summary = obs.getMetricsSummary();
        assertEquals(2L, summary.get("totalRetrievals"));
        assertEquals(1L, summary.get("cacheHits"));
        assertEquals(0.5, summary.get("cacheHitRate"));
        assertEquals(1L, summary.get("refusalCount"));
        assertEquals(1L, summary.get("graphExpandedCount"));
        assertEquals(210.0, summary.get("avgTtftMs"));
        assertEquals(2L, summary.get("feedbackUp"));
        assertEquals(1L, summary.get("feedbackDown"));
        assertTrue((Double) summary.get("satisfactionRate") > 0.66);
        long totalTimerCount = registry.find("rag.retrieval.duration").timers().stream()
                .mapToLong(io.micrometer.core.instrument.Timer::count)
                .sum();
        assertEquals(2L, totalTimerCount);
        assertEquals(1L, registry.get("rag.generation.ttft").timer().count());
    }

    @Test
    void persistsFeedbackAndQueriesRecentBadCases() {
        RagFeedbackMapper mapper = mock(RagFeedbackMapper.class);
        RagFeedback bad = new RagFeedback();
        bad.setId(10L);
        bad.setUserId(5L);
        bad.setRating("down");
        bad.setComment("引用片段不完整");
        when(mapper.selectList(any())).thenReturn(List.of(bad));
        when(mapper.selectCount(any())).thenReturn(3L, 1L);

        RagObservabilityService obs = new RagObservabilityService(providerOf(null), providerOf(mapper));
        obs.recordFeedback(5L, "conv-9", 2, "down", "引用片段不完整");
        verify(mapper).insert(any(RagFeedback.class));

        List<RagFeedback> badCases = obs.getRecentBadCases(5L, 10);
        assertEquals(1, badCases.size());
        assertEquals("引用片段不完整", badCases.get(0).getComment());

        Map<String, Object> summary = obs.getMetricsSummary();
        assertEquals(3L, summary.get("feedbackUp"));
        assertEquals(1L, summary.get("feedbackDown"));
    }
}

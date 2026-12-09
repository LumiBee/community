package com.lumibee.hive.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.RagCitationDTO;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagRetrievalCacheServiceTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    @SuppressWarnings("unchecked")
    void cachesRetrievalResultAndInvalidatesInConstantTimeOnVersionBump() {
        Map<String, String> store = new HashMap<>();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> store.get(inv.<String>getArgument(0)));
        doAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(ops.increment(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            long next = Long.parseLong(store.getOrDefault(key, "0")) + 1L;
            store.put(key, String.valueOf(next));
            return next;
        });

        RagRetrievalCacheService cache = new RagRetrievalCacheService(providerOf(redis), new ObjectMapper());
        HybridRagRetriever.RetrievalResult result = HybridRagRetriever.RetrievalResult.builder()
                .originalQuery("Redis 哨兵模式")
                .rewrittenQuery("Redis 哨兵模式")
                .mode("advanced")
                .routeType("SEMANTIC_COMPLEX")
                .vectorCandidateCount(4)
                .bm25CandidateCount(3)
                .parentExpandedCount(1)
                .rerankApplied(true)
                .latencyMs(80L)
                .documents(List.of(new Document("c1", "哨兵模式实现主从自动切换", Map.of("source_filename", "redis.md"))))
                .citations(List.of(RagCitationDTO.builder().index(1).sourceName("redis.md").docType("article").build()))
                .build();

        cache.put(1L, null, "advanced", "Redis 哨兵模式", 5, result);

        HybridRagRetriever.RetrievalResult hit = cache.get(1L, null, "advanced", "  redis  哨兵模式 ", 5, System.nanoTime());
        assertNotNull(hit);
        assertTrue(hit.isCacheHit());
        assertEquals(1, hit.getDocuments().size());
        assertEquals("哨兵模式实现主从自动切换", hit.getDocuments().get(0).getText());

        // 知识库文档变更导致版本递增后，无需删除旧 Key 即可瞬时失效
        cache.invalidateUserCache(1L);
        assertNull(cache.get(1L, null, "advanced", "Redis 哨兵模式", 5, System.nanoTime()));
    }
}

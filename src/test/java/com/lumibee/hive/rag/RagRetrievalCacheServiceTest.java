package com.lumibee.hive.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.RagCitationDTO;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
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
        when(ops.multiGet(anyList())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(0);
            return keys.stream().map(store::get).toList();
        });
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
        doAnswer(inv -> {
            Object[] all = inv.getArguments();
            List<String> keys = (List<String>) all[1];
            Object[] varargs = (all.length == 3 && all[2] instanceof Object[] arr)
                    ? arr
                    : java.util.Arrays.copyOfRange(all, 2, all.length);
            String expectedUserVer = String.valueOf(varargs[0]);
            String expectedCommVer = String.valueOf(varargs[1]);
            String payload = String.valueOf(varargs[2]);
            String checkComm = String.valueOf(varargs[4]);
            String curUser = store.getOrDefault(keys.get(0), "0");
            if (!curUser.equals(expectedUserVer)) {
                return 0L;
            }
            if ("1".equals(checkComm)) {
                String curComm = store.getOrDefault(keys.get(1), "0");
                if (!curComm.equals(expectedCommVer)) {
                    return 0L;
                }
            }
            store.put(keys.get(2), payload);
            return 1L;
        }).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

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

        // 版本递增后，旧快照尝试回填必须被 Lua 原子拒绝
        RagRetrievalCacheService.CacheVersionSnapshot staleSnapshot =
                new RagRetrievalCacheService.CacheVersionSnapshot("0", "0");
        cache.invalidateUserCache(1L);
        assertNull(cache.get(1L, null, "advanced", "Redis 哨兵模式", 5, System.nanoTime()));
        cache.putIfVersionMatches(1L, null, "advanced", "Redis 哨兵模式", 5, false, staleSnapshot, result);
        assertNull(cache.get(1L, null, "advanced", "Redis 哨兵模式", 5, System.nanoTime()));
    }
}

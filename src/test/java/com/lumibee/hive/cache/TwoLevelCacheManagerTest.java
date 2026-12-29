package com.lumibee.hive.cache;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.config.RedisConfig;
import com.lumibee.hive.dto.ArticleDetailsDTO;
import com.lumibee.hive.dto.ArticleExcerptDTO;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TwoLevelCacheManagerTest {

    @Test
    void l1HitSkipsL2AndL2HitBackfillsL1() {
        Cache l2 = mock(Cache.class);
        CacheManager l2Manager = mock(CacheManager.class);
        when(l2Manager.getCache("articles::detail")).thenReturn(l2);
        when(l2.get("slug-1")).thenReturn(new org.springframework.cache.support.SimpleValueWrapper("cached-val"));

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        TwoLevelCacheManager manager = new TwoLevelCacheManager(l2Manager, redisTemplate);
        Cache cache = manager.getCache("articles::detail");

        assertEquals("cached-val", cache.get("slug-1", String.class));
        assertEquals("cached-val", cache.get("slug-1", String.class));
        verify(l2, times(1)).get("slug-1");
    }

    @Test
    void evictAndClearSynchronizeL1L2AndPublishCrossNodeInvalidation() {
        ConcurrentMapCache l2 = new ConcurrentMapCache("articles::detail");
        l2.put("k1", "v1");
        l2.put("k2", "v2");

        CacheManager l2Manager = mock(CacheManager.class);
        when(l2Manager.getCache("articles::detail")).thenReturn(l2);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);

        TwoLevelCacheManager nodeA = new TwoLevelCacheManager(l2Manager, redisTemplate);
        TwoLevelCacheManager nodeB = new TwoLevelCacheManager(l2Manager, redisTemplate);

        Cache cacheA = nodeA.getCache("articles::detail");
        Cache cacheB = nodeB.getCache("articles::detail");

        assertEquals("v1", cacheA.get("k1", String.class));
        assertEquals("v1", cacheB.get("k1", String.class));
        assertEquals("v2", cacheB.get("k2", String.class));

        cacheA.evict("k1");
        verify(redisTemplate).convertAndSend(eq(TwoLevelCacheManager.EVICT_CHANNEL), contains("articles::detail|k1"));

        // 自身实例 ID 发出的消息必须被忽略
        nodeA.handleRemoteInvalidation(nodeA.getInstanceId() + "|articles::detail|k2");
        assertNotNull(((TwoLevelCache) cacheA).localSize());

        // 模拟 nodeB 收到 nodeA 的单键失效消息
        nodeB.handleRemoteInvalidation(nodeA.getInstanceId() + "|articles::detail|k1");
        @SuppressWarnings("unchecked")
        com.github.benmanes.caffeine.cache.Cache<Object, Object> l1B =
                (com.github.benmanes.caffeine.cache.Cache<Object, Object>) cacheB.getNativeCache();
        assertNull(l1B.getIfPresent("k1"));

        // 模拟清空整个缓存区间
        cacheA.clear();
        nodeB.handleRemoteInvalidation(nodeA.getInstanceId() + "|articles::detail|*");
        assertEquals(0L, ((TwoLevelCache) cacheB).localSize());
    }

    @Test
    void redisObjectMapperAllowsDomainDtosAndBlocksUntrustedPolymorphicGadgets() throws Exception {
        ObjectMapper mapper = RedisConfig.createRedisObjectMapper();

        ArticleDetailsDTO dto = new ArticleDetailsDTO();
        dto.setArticleId(101);
        dto.setTitle("二级缓存测试");
        dto.setUserId(42L);
        dto.setGmtModified(LocalDateTime.of(2026, 12, 14, 10, 30));

        String dtoJson = mapper.writeValueAsString(dto);
        Object decodedDto = mapper.readValue(dtoJson, Object.class);
        assertTrue(decodedDto instanceof ArticleDetailsDTO);
        assertEquals("二级缓存测试", ((ArticleDetailsDTO) decodedDto).getTitle());

        Page<ArticleExcerptDTO> page = new Page<>(1, 10);
        ArticleExcerptDTO excerpt = new ArticleExcerptDTO();
        excerpt.setArticleId(7);
        excerpt.setTitle("分页摘要");
        page.setRecords(List.of(excerpt));
        String pageJson = mapper.writeValueAsString(page);
        Object decodedPage = mapper.readValue(pageJson, Object.class);
        assertTrue(decodedPage instanceof Page<?>);

        String gadgetJson = "[\"javax.naming.InitialContext\",{}]";
        assertThrows(Exception.class, () -> mapper.readValue(gadgetJson, Object.class));
    }

    @Test
    void normalizesKeysCachesNullSentinelAndEvictsByPrefix() {
        ConcurrentMapCache l2 = new ConcurrentMapCache("articles::list");
        CacheManager l2Manager = mock(CacheManager.class);
        when(l2Manager.getCache("articles::list")).thenReturn(l2);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);

        TwoLevelCacheManager manager = new TwoLevelCacheManager(l2Manager, redisTemplate);
        TwoLevelCache cache = (TwoLevelCache) manager.getCache("articles::list");

        cache.put(123, "int-key-val");
        assertEquals("int-key-val", cache.get("123", String.class));

        cache.putLocal("missing", null);
        Cache.ValueWrapper nullHit = cache.get("missing");
        assertNotNull(nullHit);
        assertNull(nullHit.get());

        cache.putLocal("user:42:p1", "a");
        cache.putLocal("user:42:p2", "b");
        cache.putLocal("user:99:p1", "c");
        cache.evictLocalByKeyPrefix("user:42:");
        assertNull(cache.get("user:42:p1"));
        assertNull(cache.get("user:42:p2"));
        assertEquals("c", cache.get("user:99:p1", String.class));
    }
}

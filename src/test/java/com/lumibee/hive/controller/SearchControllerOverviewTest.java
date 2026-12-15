package com.lumibee.hive.controller;

import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.service.ArticleRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SearchControllerOverviewTest {

    @Mock
    private ArticleRepository articleRepository;

    @Mock
    private ArticleMapper articleMapper;

    @InjectMocks
    private SearchController searchController;

    @Test
    @SuppressWarnings("unchecked")
    void overviewSynthesizesFallbackSummaryWithSourceLinks() {
        ArticleDocument doc = new ArticleDocument();
        doc.setId(5);
        doc.setTitle("Spring Security 过滤器链解析");
        doc.setSlug("spring-security-filter-chain");
        doc.setExcerpt("详述 SecurityFilterChain 与 JwtAuthenticationFilter 的执行顺序。");

        when(articleRepository.findByTitleOrContentWithPrefix("Security")).thenReturn(List.of(doc));

        ResponseEntity<Map<String, Object>> response = searchController.searchOverview("Security");
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        String summary = String.valueOf(response.getBody().get("summary"));
        assertTrue(summary.contains("Spring Security 过滤器链解析"));

        List<Map<String, Object>> sources = (List<Map<String, Object>>) response.getBody().get("sources");
        assertEquals(1, sources.size());
        assertEquals("spring-security-filter-chain", sources.get(0).get("slug"));
    }

    @Test
    void overviewRejectsOverlongQueryWithBadRequest() {
        String tooLong = "a".repeat(121);
        ResponseEntity<Map<String, Object>> response = searchController.searchOverview(tooLong, null);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    void overviewCachesRepeatedQueryWithoutRequeryingBackend() {
        ArticleDocument doc = new ArticleDocument();
        doc.setId(8);
        doc.setTitle("Redis 分布式锁");
        doc.setSlug("redis-lock");
        doc.setExcerpt("Redisson 看门狗自动续期原理");

        when(articleRepository.findByTitleOrContentWithPrefix("Redisson")).thenReturn(List.of(doc));

        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn("10.0.0.1");

        ResponseEntity<Map<String, Object>> first = searchController.searchOverview("Redisson", req);
        ResponseEntity<Map<String, Object>> second = searchController.searchOverview("  redisson ", req);

        assertEquals(HttpStatus.OK, first.getStatusCode());
        assertEquals(false, first.getBody().get("cached"));
        assertEquals(HttpStatus.OK, second.getStatusCode());
        assertEquals(true, second.getBody().get("cached"));
        verify(articleRepository, times(1)).findByTitleOrContentWithPrefix("Redisson");
    }

    @Test
    void overviewRateLimitsExcessiveUncachedRequestsPerIp() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn("192.168.10.99");

        for (int i = 0; i < 10; i++) {
            String q = "unique-query-" + i;
            when(articleRepository.findByTitleOrContentWithPrefix(q)).thenReturn(List.of());
            ResponseEntity<Map<String, Object>> res = searchController.searchOverview(q, req);
            assertEquals(HttpStatus.OK, res.getStatusCode());
        }

        ResponseEntity<Map<String, Object>> blocked = searchController.searchOverview("unique-query-overflow", req);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, blocked.getStatusCode());
    }
}

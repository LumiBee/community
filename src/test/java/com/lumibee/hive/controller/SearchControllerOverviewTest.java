package com.lumibee.hive.controller;

import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.service.ArticleRepository;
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
}

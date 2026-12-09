package com.lumibee.hive.tools;

import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.service.ArticleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CommunityArticleSearchToolTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    void fallsBackToMysqlWhenElasticsearchThrows() {
        ArticleRepository repo = mock(ArticleRepository.class);
        when(repo.findByTitleOrContentWithPrefix("Redis")).thenThrow(new RuntimeException("ES offline"));

        Article article = new Article();
        article.setArticleId(10);
        article.setTitle("Redis 持久化解析");
        article.setSlug("redis-persistence");
        article.setExcerpt("深入对比 RDB 与 AOF 机制。");

        ArticleMapper mapper = mock(ArticleMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of(article));

        CommunityArticleSearchTool tool = new CommunityArticleSearchTool(providerOf(repo), providerOf(mapper));
        String out = tool.searchCommunityArticles("Redis");

        assertTrue(out.contains("Redis 持久化解析"));
        assertTrue(out.contains("/article/redis-persistence"));
    }
}

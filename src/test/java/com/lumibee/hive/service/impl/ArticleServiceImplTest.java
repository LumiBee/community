package com.lumibee.hive.service.impl;

import com.lumibee.hive.dto.ArticleDetailsDTO;
import com.lumibee.hive.dto.ArticlePublishRequestDTO;
import com.lumibee.hive.mapper.ArticleFavoritesMapper;
import com.lumibee.hive.mapper.ArticleLikesMapper;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.CommentMapper;
import com.lumibee.hive.mapper.PortfolioMapper;
import com.lumibee.hive.mapper.UserMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.ArticleRepository;
import com.lumibee.hive.service.CacheBreakdownProtectionService;
import com.lumibee.hive.service.PortfolioService;
import com.lumibee.hive.service.RedisClearCacheService;
import com.lumibee.hive.service.RedisCounterService;
import com.lumibee.hive.service.RedisPopularArticleService;
import com.lumibee.hive.service.TagService;
import com.lumibee.hive.service.UserService;
import com.lumibee.hive.service.support.ArticleDtoAssembler;
import com.lumibee.hive.service.support.ArticlePublishHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ArticleServiceImplTest {

    @Mock private ArticleMapper articleMapper;
    @Mock private PortfolioMapper portfolioMapper;
    @Mock private UserService userService;
    @Mock private UserMapper userMapper;
    @Mock private TagService tagService;
    @Mock private PortfolioService portfolioService;
    @Mock private ArticleLikesMapper articleLikesMapper;
    @Mock private CommentMapper commentMapper;
    @Mock private ArticleRepository articleRepository;
    @Mock private ArticleFavoritesMapper favoriteMapper;
    @Mock private CacheManager cacheManager;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private RedisClearCacheService redisClearCacheService;
    @Mock private RedisCounterService redisCounterService;
    @Mock private RedisPopularArticleService redisPopularArticleService;
    @Mock private CacheBreakdownProtectionService cacheBreakdownProtectionService;
    @Mock private ArticleDtoAssembler articleDtoAssembler;
    @Mock private ArticlePublishHelper articlePublishHelper;

    @InjectMocks
    private ArticleServiceImpl articleService;

    @Test
    void getArticleByIdDelegatesToCacheBreakdownProtection() {
        ArticleDetailsDTO dto = new ArticleDetailsDTO();
        dto.setArticleId(15);
        dto.setTitle("Test Article");

        when(cacheBreakdownProtectionService.getWithBreakdownProtection(
                eq("articles::detail"), eq("15"), any()))
                .thenReturn(dto);

        ArticleDetailsDTO res = articleService.getArticleById(15);
        assertNotNull(res);
        assertEquals("Test Article", res.getTitle());
    }

    @Test
    void getArticleBySlugReturnsDefensiveCopySoUserStateNeverPollutesL1Cache() {
        ArticleDetailsDTO cached = new ArticleDetailsDTO();
        cached.setArticleId(106);
        cached.setSlug("race-condition");
        cached.setTitle("竞态条件");
        cached.setFavoriteCount(3);
        cached.setLiked(false);
        cached.setFollowed(false);

        when(cacheBreakdownProtectionService.getWithBreakdownProtection(
                eq("articles::detail"), eq("race-condition"), any()))
                .thenReturn(cached);
        when(redisCounterService.getArticleViewCount(106)).thenReturn(10);
        when(redisCounterService.recordView(106, 1L, "127.0.0.1")).thenReturn(false);

        ArticleDetailsDTO viewForUserA = articleService.getArticleBySlug("race-condition", 1L, "127.0.0.1");
        assertNotSame(cached, viewForUserA);
        viewForUserA.setLiked(true);
        viewForUserA.setFollowed(true);

        when(redisCounterService.recordView(106, null, "10.0.0.1")).thenReturn(false);
        ArticleDetailsDTO viewForAnon = articleService.getArticleBySlug("race-condition", null, "10.0.0.1");
        assertNotSame(cached, viewForAnon);
        assertFalse(viewForAnon.isLiked());
        assertFalse(viewForAnon.isFollowed());
        assertFalse(cached.isLiked());
        assertFalse(cached.isFollowed());
        assertTrue(viewForUserA.isLiked());
    }

    @Test
    void publishArticleCreatesNewArticleDelegatesToHelperAndReturnsDetails() {
        ArticlePublishRequestDTO req = new ArticlePublishRequestDTO();
        req.setTitle("RAG 实战");
        req.setContent("正文内容");
        req.setExcerpt("摘要");

        when(articleMapper.selectOne(any())).thenReturn(null);
        when(articleMapper.insert(any(Article.class))).thenAnswer(inv -> {
            Article a = inv.getArgument(0);
            a.setArticleId(88);
            return 1;
        });
        when(articlePublishHelper.createUniqueSlug("RAG 实战")).thenReturn("rag-shi-zhan");

        ArticleDetailsDTO expected = new ArticleDetailsDTO();
        expected.setArticleId(88);
        expected.setSlug("rag-shi-zhan");
        when(cacheBreakdownProtectionService.getWithBreakdownProtection(
                eq("articles::detail"), eq("rag-shi-zhan"), any()))
                .thenReturn(expected);
        when(redisCounterService.getArticleViewCount(88)).thenReturn(0);

        ArticleDetailsDTO result = articleService.publishArticle(req, 1L);
        assertEquals("rag-shi-zhan", result.getSlug());
        verify(articleMapper).insert(any(Article.class));
        verify(articlePublishHelper).processArticlePublishOperations(any(Article.class), eq(req), eq(1L), eq(true));
    }

    @Test
    void deleteArticleByIdRejectsNonAuthor() {
        Article article = new Article();
        article.setArticleId(20);
        article.setUserId(1L);
        when(articleMapper.selectById(20)).thenReturn(article);

        assertThrows(RuntimeException.class, () -> articleService.deleteArticleById(20, 2L));
    }

    @Test
    void setArticleFeaturedRequiresAdminRoleAndEvictsDetailCache() {
        assertThrows(SecurityException.class,
                () -> articleService.setArticleFeatured(10, true, User.UserRole.regular));

        Article article = new Article();
        article.setArticleId(10);
        article.setSlug("featured-post");
        when(articleMapper.selectById(10)).thenReturn(article);
        Cache detailCache = mock(Cache.class);
        when(cacheManager.getCache("articles::detail")).thenReturn(detailCache);

        articleService.setArticleFeatured(10, true, User.UserRole.admin);
        verify(articleMapper).updateById(article);
        verify(detailCache).evict("featured-post");
        verify(detailCache).evict("10");
    }
}

package com.lumibee.hive.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.lumibee.hive.cache.TwoLevelCacheManager;
import com.lumibee.hive.dto.ArticleDetailsDTO;
import com.lumibee.hive.dto.ArticleExcerptDTO;
import com.lumibee.hive.dto.ArticlePublishRequestDTO;
import com.lumibee.hive.dto.DraftDTO;
import com.lumibee.hive.dto.LikeResponse;
import com.lumibee.hive.dto.TagDTO;
import com.lumibee.hive.mapper.ArticleFavoritesMapper;
import com.lumibee.hive.mapper.ArticleLikesMapper;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.CommentMapper;
import com.lumibee.hive.mapper.PortfolioMapper;
import com.lumibee.hive.mapper.UserMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.model.Comments;
import com.lumibee.hive.model.Portfolio;
import com.lumibee.hive.model.Tag;
import com.lumibee.hive.model.User;
import com.lumibee.hive.rag.ArticleKnowledgeSyncListener;
import com.lumibee.hive.service.ArticleRepository;
import com.lumibee.hive.service.ArticleService;
import com.lumibee.hive.service.CacheBreakdownProtectionService;
import com.lumibee.hive.service.PortfolioService;
import com.lumibee.hive.service.RedisClearCacheService;
import com.lumibee.hive.service.RedisCounterService;
import com.lumibee.hive.service.RedisPopularArticleService;
import com.lumibee.hive.service.SyncOutboxService;
import com.lumibee.hive.service.TagService;
import com.lumibee.hive.service.UserService;
import com.lumibee.hive.service.support.ArticleDtoAssembler;
import com.lumibee.hive.service.support.ArticlePublishHelper;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.support.NoOpCacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 文章核心业务实现类：负责文章查询、发布、更新、删除、草稿与点赞。
 * DTO 组装与发布后异步同步由 ArticleDtoAssembler、ArticlePublishHelper 协作完成。
 */
@Service
@Log4j2
public class ArticleServiceImpl implements ArticleService {

    @Autowired
    private ArticleMapper articleMapper;
    @Autowired
    private PortfolioMapper portfolioMapper;
    @Autowired
    private UserService userService;
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private TagService tagService;
    @Autowired
    private PortfolioService portfolioService;
    @Autowired
    private ArticleLikesMapper articleLikesMapper;
    @Autowired(required = false)
    private CommentMapper commentMapper;
    @Autowired
    private ArticleRepository articleRepository;
    @Autowired
    private ArticleFavoritesMapper favoriteMapper;
    @Autowired
    private CacheManager cacheManager;
    @Autowired(required = false)
    private ApplicationEventPublisher eventPublisher;
    @Autowired
    private RedisClearCacheService redisClearCacheService;
    @Autowired
    private RedisCounterService redisCounterService;
    @Autowired
    private RedisPopularArticleService redisPopularArticleService;
    @Autowired
    private CacheBreakdownProtectionService cacheBreakdownProtectionService;
    @Autowired
    private ArticleDtoAssembler articleDtoAssembler;
    @Autowired
    private ArticlePublishHelper articlePublishHelper;
    @Autowired(required = false)
    private SyncOutboxService syncOutboxService;

    @Value("${hive.cache.local-counter-snapshot.enabled:false}")
    private boolean localCounterSnapshotEnabled = false;

    @Value("${hive.article.sync-es-on-read:false}")
    private boolean syncEsOnRead;

    private final com.github.benmanes.caffeine.cache.Cache<String, Boolean> recentViewerDedup = Caffeine.newBuilder()
            .maximumSize(4096)
            .expireAfterWrite(Duration.ofSeconds(60))
            .build();
    private final com.github.benmanes.caffeine.cache.Cache<Integer, Integer> localViewCountSnapshot = Caffeine.newBuilder()
            .maximumSize(1024)
            .expireAfterWrite(Duration.ofSeconds(5))
            .build();
    private final com.github.benmanes.caffeine.cache.Cache<Integer, Integer> localFavoriteCountSnapshot = Caffeine.newBuilder()
            .maximumSize(1024)
            .expireAfterWrite(Duration.ofSeconds(5))
            .build();

    private boolean isNoCacheMode() {
        return cacheManager instanceof NoOpCacheManager;
    }

    private boolean isTwoLevelCacheEnabled() {
        return localCounterSnapshotEnabled;
    }

    @Override
    @Transactional(readOnly = true)
    @Cacheable(value = "articles::list::homepage", key = "'page:' + #pageNum + '::size:' + #pageSize")
    public Page<ArticleExcerptDTO> getHomepageArticle(long pageNum, long pageSize) {
        return getHomepageArticleWithBreakdownProtection(pageNum, pageSize);
    }

    private Page<ArticleExcerptDTO> getHomepageArticleWithBreakdownProtection(long pageNum, long pageSize) {
        String cacheKey = "page:" + pageNum + "::size:" + pageSize;
        return cacheBreakdownProtectionService.getWithBreakdownProtection(
                "articles::list::homepage",
                cacheKey,
                () -> loadHomepageArticleFromDatabase(pageNum, pageSize));
    }

    private Page<ArticleExcerptDTO> loadHomepageArticleFromDatabase(long pageNum, long pageSize) {
        Page<Article> articlePageRequest = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<Article> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(Article::getStatus, Article.ArticleStatus.published)
                .eq(Article::getDeleted, 0)
                .orderByDesc(Article::getGmtModified);
        return articleDtoAssembler.buildArticleExcerptPage(pageNum, pageSize, articlePageRequest, queryWrapper);
    }

    @Override
    @Cacheable(value = "articles::list::all", key = "''")
    @Transactional(readOnly = true)
    public List<ArticleDetailsDTO> selectAll() {
        QueryWrapper<Article> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("deleted", 0)
                .eq("status", Article.ArticleStatus.published)
                .orderByDesc("gmt_modified");
        List<Article> articles = articleMapper.selectList(queryWrapper);
        if (articles.isEmpty()) {
            return new ArrayList<>();
        }

        List<Long> userIds = articles.stream().map(Article::getUserId).distinct().collect(Collectors.toList());
        Map<Long, User> userMap = userMapper.selectByIds(userIds).stream()
                .collect(Collectors.toMap(User::getId, user -> user));

        List<ArticleDetailsDTO> articleDetailsDTOs = new ArrayList<>();
        for (Article article : articles) {
            ArticleDetailsDTO articleDetailsDTO = new ArticleDetailsDTO();
            BeanUtils.copyProperties(article, articleDetailsDTO);
            User user = userMap.get(article.getUserId());
            if (user != null) {
                articleDetailsDTO.setUserName(user.getName());
            }
            articleDetailsDTOs.add(articleDetailsDTO);
        }
        return articleDetailsDTOs;
    }

    @Override
    @Cacheable(value = "articles::list::popular", key = "#limit")
    @Transactional(readOnly = true)
    public List<ArticleExcerptDTO> getPopularArticles(int limit) {
        try {
            List<String> popularArticleIds = redisPopularArticleService.getPopularArticleIds(limit);
            if (!popularArticleIds.isEmpty()) {
                List<ArticleExcerptDTO> cachedArticles = redisPopularArticleService
                        .getArticleExcerpts(popularArticleIds);
                if (!cachedArticles.isEmpty()) {
                    return cachedArticles;
                }
            }

            List<ArticleExcerptDTO> dbResult = articleMapper.getPopularArticles(limit);
            for (ArticleExcerptDTO article : dbResult) {
                try {
                    int viewCount = article.getViewCount() != null ? article.getViewCount() : 0;
                    int likeCount = redisCounterService.getArticleLikeCount(article.getArticleId());
                    Article fullArticle = articleMapper.selectById(article.getArticleId());
                    LocalDateTime publishTime = fullArticle != null ? fullArticle.getGmtCreate() : null;

                    redisPopularArticleService.updateArticlePopularity(
                            article.getArticleId(), viewCount, likeCount, 0, publishTime);
                    redisPopularArticleService.cacheArticleExcerpt(article);
                } catch (Exception e) {
                    log.warn("同步文章到 Redis 失败: articleId={}", article.getArticleId(), e);
                }
            }
            return dbResult;
        } catch (Exception e) {
            log.error("获取热门文章失败: limit={}", limit, e);
            return articleMapper.getPopularArticles(limit);
        }
    }

    @Override
    @Cacheable(value = "articles::list::featured", key = "''")
    @Transactional(readOnly = true)
    public List<ArticleExcerptDTO> getFeaturedArticles() {
        QueryWrapper<Article> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("deleted", 0)
                .eq("status", Article.ArticleStatus.published)
                .eq("is_featured", true)
                .orderByDesc("gmt_modified");

        List<Article> featuredArticles = articleMapper.selectList(queryWrapper);
        if (featuredArticles.isEmpty()) {
            return new ArrayList<>();
        }

        List<Long> userIds = featuredArticles.stream().map(Article::getUserId).distinct().collect(Collectors.toList());
        Map<Long, User> userMap = userMapper.selectByIds(userIds).stream()
                .collect(Collectors.toMap(User::getId, user -> user));

        List<ArticleExcerptDTO> articleExcerptDTOS = new ArrayList<>();
        for (Article article : featuredArticles) {
            ArticleExcerptDTO articleDTO = new ArticleExcerptDTO();
            BeanUtils.copyProperties(article, articleDTO);
            User user = userMap.get(article.getUserId());
            if (user != null) {
                articleDTO.setUserName(user.getName());
                articleDTO.setAvatarUrl(user.getAvatarUrl());
            }
            articleExcerptDTOS.add(articleDTO);
        }
        return articleExcerptDTOS;
    }

    @Override
    @Cacheable(value = "articles::list::tag", key = "#tagSlug")
    @Transactional(readOnly = true)
    public List<ArticleExcerptDTO> getArticlesByTagSlug(String tagSlug) {
        TagDTO tag = tagService.selectTagBySlug(tagSlug);
        if (tag == null) {
            return new ArrayList<>();
        }
        return articleMapper.getArticlesByTagId(tag.getTagId());
    }

    @Override
    @Cacheable(value = "articles::list::portfolio", key = "#id")
    @Transactional(readOnly = true)
    public List<ArticleExcerptDTO> getArticlesByPortfolioId(int id) {
        return articleMapper.getArticlesByPortfolioId(id);
    }

    @Override
    @Cacheable(value = "articles::list::user::published", key = "#userId + '::' + #pageNum + '::' + #pageSize + '::' + (#keyword != null ? #keyword : '')")
    @Transactional(readOnly = true)
    public Page<ArticleExcerptDTO> getProfilePageArticle(long userId, long pageNum, long pageSize, String keyword) {
        Page<Article> articleProfilePageRequest = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<Article> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(Article::getStatus, Article.ArticleStatus.published)
                .eq(Article::getDeleted, 0)
                .eq(Article::getUserId, userId);

        if (keyword != null && !keyword.trim().isEmpty()) {
            queryWrapper.and(wrapper -> wrapper.like(Article::getTitle, keyword.trim()));
        }
        queryWrapper.orderByDesc(Article::getGmtModified);
        return articleDtoAssembler.buildArticleExcerptPage(pageNum, pageSize, articleProfilePageRequest, queryWrapper);
    }

    @Override
    @Cacheable(value = "articles::list::user::draft", key = "#userId")
    @Transactional(readOnly = true)
    public List<DraftDTO> getDraftPageArticle(long userId) {
        LambdaQueryWrapper<Article> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(Article::getStatus, Article.ArticleStatus.draft)
                .eq(Article::getDeleted, 0)
                .eq(Article::getUserId, userId)
                .orderByDesc(Article::getGmtModified);

        return articleMapper.selectList(queryWrapper).stream()
                .map(articleDtoAssembler::convertToDraftDTO)
                .collect(Collectors.toList());
    }

    @Override
    public ArticleDetailsDTO getArticleBySlug(String slug) {
        return getArticleBySlugWithBreakdownProtection(slug, null, null, false);
    }

    @Override
    public ArticleDetailsDTO getArticleBySlug(String slug, Long userId, String ipAddress) {
        return getArticleBySlugWithBreakdownProtection(slug, userId, ipAddress, true);
    }

    private ArticleDetailsDTO getArticleBySlugWithBreakdownProtection(
            String slug, Long userId, String ipAddress, boolean incrementView) {
        ArticleDetailsDTO cached = cacheBreakdownProtectionService.getWithBreakdownProtection(
                "articles::detail",
                slug,
                () -> loadArticleFromDatabaseWithSlug(slug));

        if (cached == null) {
            return null;
        }
        ArticleDetailsDTO article = cached.copyView();
        if (incrementView) {
            article.setViewCount(incrementAndGetViewCount(article.getArticleId(), userId, ipAddress));
        } else {
            article.setViewCount(getCachedViewCount(article.getArticleId()));
        }
        if (article.getFavoriteCount() == null) {
            article.setFavoriteCount(getFavoriteCount(article.getArticleId()));
        }
        return article;
    }

    private int getCachedViewCount(Integer articleId) {
        if (isNoCacheMode()) {
            Article a = articleMapper.selectById(articleId);
            return a != null && a.getViewCount() != null ? a.getViewCount() : 0;
        }
        if (isTwoLevelCacheEnabled()) {
            Integer snap = localViewCountSnapshot.getIfPresent(articleId);
            if (snap != null) {
                return snap;
            }
        }
        int count = redisCounterService.getArticleViewCount(articleId);
        if (isTwoLevelCacheEnabled()) {
            localViewCountSnapshot.put(articleId, count);
        }
        return count;
    }

    private int incrementAndGetViewCount(Integer articleId, Long userId, String ipAddress) {
        if (isNoCacheMode()) {
            articleMapper.incrementViewCount(articleId);
            Article a = articleMapper.selectById(articleId);
            return a != null && a.getViewCount() != null ? a.getViewCount() : 0;
        }
        if (isTwoLevelCacheEnabled()) {
            String viewerKey = articleId + ":" + (userId != null ? "u:" + userId : "ip:" + (ipAddress != null ? ipAddress : "unknown"));
            if (recentViewerDedup.getIfPresent(viewerKey) != null) {
                return getCachedViewCount(articleId);
            }
            recentViewerDedup.put(viewerKey, Boolean.TRUE);
        }

        Integer currentViewCount = redisCounterService.getArticleViewCount(articleId);
        boolean isNewView = redisCounterService.recordView(articleId, userId, ipAddress);
        if (!isNewView) {
            if (isTwoLevelCacheEnabled()) {
                localViewCountSnapshot.put(articleId, currentViewCount);
            }
            return currentViewCount;
        }
        int finalViewCount = redisCounterService.incrementArticleView(articleId);
        if (isTwoLevelCacheEnabled()) {
            localViewCountSnapshot.put(articleId, finalViewCount);
        }
        try {
            redisPopularArticleService.incrementArticleView(articleId);
        } catch (Exception e) {
            log.warn("更新文章热度分数失败: articleId={}", articleId, e);
        }
        return finalViewCount;
    }

    private ArticleDetailsDTO loadArticleFromDatabaseWithSlug(String slug) {
        QueryWrapper<Article> wrapper = new QueryWrapper<>();
        wrapper.eq("slug", slug).eq("deleted", 0);
        Article article = articleMapper.selectOne(wrapper);
        if (article == null) {
            return null;
        }

        try {
            articleDtoAssembler.hydrateArticleCounters(article);

            User user = userService.selectById(article.getUserId());
            Portfolio portfolio = article.getPortfolioId() != null
                    ? portfolioMapper.selectById(article.getPortfolioId())
                    : null;
            List<Tag> tags = tagService.selectTagsByArticleId(article.getArticleId());

            ArticleDetailsDTO articleDetailsDTO = new ArticleDetailsDTO();
            BeanUtils.copyProperties(article, articleDetailsDTO);
            if (user != null) {
                articleDetailsDTO.setUserId(user.getId());
                articleDetailsDTO.setUserName(user.getName());
                articleDetailsDTO.setAvatarUrl(user.getAvatarUrl());
                articleDetailsDTO.setBackgroundUrl(user.getBackgroundImgUrl());
                articleDetailsDTO.setUserBio(user.getBio());

                Integer userFollowersCount = userService.countFansByUserId(user.getId());
                Integer userFollowingCount = userService.countFollowingByUserId(user.getId());
                int userArticleCount = redisCounterService.getUserArticleCount(user.getId());
                if (!redisCounterService.existsUserArticleCount(user.getId())) {
                    Integer dbCount = articleMapper.countArticlesByUserId(user.getId());
                    userArticleCount = dbCount != null ? dbCount : 0;
                    redisCounterService.setUserArticleCount(user.getId(), userArticleCount);
                }

                articleDetailsDTO.setUserArticleCount(userArticleCount);
                articleDetailsDTO.setUserFollowersCount(userFollowersCount);
                articleDetailsDTO.setUserFollowingCount(userFollowingCount);
            }
            if (portfolio != null) {
                articleDetailsDTO.setPortfolio(articleDtoAssembler.convertToPortfolioDTO(portfolio));
            }
            if (tags != null && !tags.isEmpty()) {
                articleDetailsDTO.setTags(tags.stream()
                        .map(articleDtoAssembler::convertToTagDTO)
                        .collect(Collectors.toList()));
            }

            if (syncEsOnRead && article.getStatus() == Article.ArticleStatus.published) {
                syncElasticsearchIndexIfMissing(article, user);
            }

            articleDetailsDTO.setFavoriteCount(getFavoriteCount(article.getArticleId()));
            articleDetailsDTO.setLiked(false);
            articleDetailsDTO.setFollowed(false);
            articleDetailsDTO.setFavorited(false);
            return articleDetailsDTO;
        } catch (Exception e) {
            log.error("获取文章详情失败: slug={}", slug, e);
            return null;
        }
    }

    private void syncElasticsearchIndexIfMissing(Article article, User user) {
        if (article == null || article.getStatus() != Article.ArticleStatus.published) {
            return;
        }
        try {
            if (!articleRepository.existsById(article.getArticleId())) {
                ArticleDocument articleDocument = new ArticleDocument();
                articleDocument.setId(article.getArticleId());
                articleDocument.setContent(article.getContent());
                articleDocument.setExcerpt(article.getExcerpt());
                articleDocument.setUserName(user != null ? user.getName() : "");
                articleDocument.setTitle(article.getTitle());
                articleDocument.setSlug(article.getSlug());
                articleDocument.setLikes(article.getLikes());
                articleDocument.setViewCount(article.getViewCount());
                articleDocument.setAvatarUrl(user != null ? user.getAvatarUrl() : "");
                articleDocument.setGmtModified(
                        article.getGmtModified() != null ? article.getGmtModified().toString() : null);
                articleDocument.setBackgroundUrl(article.getBackgroundUrl());
                articleDocument.setUserId(article.getUserId());
                articleDocument.setStatus("published");
                articleRepository.save(articleDocument);
            }
        } catch (Exception e) {
            log.warn("Elasticsearch 索引文章失败（已降级忽略）: articleId={}, err={}", article.getArticleId(), e.getMessage());
        }
    }

    @Override
    public ArticleDetailsDTO getArticleById(int articleId) {
        ArticleDetailsDTO cached = cacheBreakdownProtectionService.getWithBreakdownProtection(
                "articles::detail",
                String.valueOf(articleId),
                () -> loadArticleFromDatabaseWithId(articleId));
        return cached != null ? cached.copyView() : null;
    }

    private ArticleDetailsDTO loadArticleFromDatabaseWithId(int articleId) {
        QueryWrapper<Article> wrapper = new QueryWrapper<>();
        wrapper.eq("article_id", articleId).eq("deleted", 0);
        Article article = articleMapper.selectOne(wrapper);
        return article != null ? articleDtoAssembler.convertToArticleDetailsDTO(article) : null;
    }

    @Override
    @Transactional
    public LikeResponse toggleLike(long userId, int articleId) {
        // 先确保点赞计数已从 DB 回填至 Redis，防止重启清缓存后一次点赞把历史点赞数覆写为 1
        if (!redisCounterService.existsArticleLikeCount(articleId)) {
            Integer dbLikes = articleMapper.countLikes(articleId);
            redisCounterService.setArticleLikeCount(articleId, dbLikes != null ? dbLikes : 0);
        }

        boolean isCurrentlyLiked = articleLikesMapper.toggleLike(userId, articleId) == null;
        boolean newLikedStatus;

        if (isCurrentlyLiked) {
            articleLikesMapper.insertLike(userId, articleId);
            articleMapper.updateArticleLikes(articleId, 1);
            redisCounterService.incrementArticleLike(articleId);
            newLikedStatus = true;
        } else {
            articleLikesMapper.deleteLike(userId, articleId);
            articleMapper.updateArticleLikes(articleId, -1);
            redisCounterService.decrementArticleLike(articleId);
            newLikedStatus = false;
        }

        Article article = articleMapper.selectById(articleId);
        if (article != null) {
            redisClearCacheService.clearArticleRelatedCaches(article);
        }

        int likesCount;
        if (!redisCounterService.existsArticleLikeCount(articleId)) {
            likesCount = articleMapper.countLikes(articleId);
            redisCounterService.setArticleLikeCount(articleId, likesCount);
        } else {
            likesCount = redisCounterService.getArticleLikeCount(articleId);
        }

        if (article != null) {
            try {
                int viewCount = redisCounterService.getArticleViewCount(articleId);
                int commentCount = 0;
                if (commentMapper != null) {
                    Long count = commentMapper.selectCount(new LambdaQueryWrapper<Comments>()
                            .eq(Comments::getArticleId, articleId)
                            .eq(Comments::getDeleted, 0));
                    commentCount = count != null ? count.intValue() : 0;
                }
                redisPopularArticleService.updateArticlePopularity(
                        articleId, viewCount, likesCount, commentCount, article.getGmtCreate());
            } catch (Exception e) {
                log.warn("更新文章热度分数失败: articleId={}", articleId, e);
            }
        }

        return new LikeResponse(true, newLikedStatus, likesCount);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isUserLiked(long userId, int articleId) {
        return articleLikesMapper.toggleLike(userId, articleId) != null;
    }

    @Override
    @Transactional
    public ArticleDetailsDTO publishArticle(ArticlePublishRequestDTO requestDTO, long userId) {
        if (requestDTO.getArticleId() != null) {
            return updateArticle(requestDTO.getArticleId(), requestDTO, userId);
        }

        QueryWrapper<Article> draftQuery = new QueryWrapper<>();
        draftQuery.eq("title", requestDTO.getTitle())
                .eq("user_id", userId)
                .eq("status", Article.ArticleStatus.draft)
                .eq("deleted", 0)
                .orderByDesc("gmt_modified")
                .last("LIMIT 1");

        Article existingArticle = articleMapper.selectOne(draftQuery);
        Article article;
        boolean isNewArticle;

        if (existingArticle != null && existingArticle.getStatus() == Article.ArticleStatus.draft) {
            article = existingArticle;
            article.setContent(requestDTO.getContent());
            article.setExcerpt(requestDTO.getExcerpt());
            article.setGmtModified(LocalDateTime.now());
            article.setStatus(Article.ArticleStatus.published);
            isNewArticle = false;
        } else {
            article = new Article();
            article.setTitle(requestDTO.getTitle());
            article.setContent(requestDTO.getContent());
            article.setExcerpt(requestDTO.getExcerpt());
            article.setUserId(userId);
            article.setGmtCreate(LocalDateTime.now());
            article.setGmtModified(LocalDateTime.now());
            article.setStatus(Article.ArticleStatus.published);
            article.setSlug(articlePublishHelper.createUniqueSlug(requestDTO.getTitle()));
            isNewArticle = true;
        }

        if (requestDTO.getCoverImg() != null) {
            article.setBackgroundUrl(requestDTO.getCoverImg());
        }
        if (requestDTO.getAllowComments() != null) {
            article.setAllowComments(requestDTO.getAllowComments() ? 1 : 0);
        }
        article.setSyncVersion((article.getSyncVersion() != null ? article.getSyncVersion() : 0L) + 1L);

        if (requestDTO.getPortfolioName() != null && !requestDTO.getPortfolioName().isEmpty()) {
            Integer portfolioId = portfolioService.selectOrCreatePortfolio(requestDTO.getPortfolioName(), userId).getId();
            article.setPortfolioId(portfolioId);
            portfolioService.updatePortfolioGmt(portfolioId, userId);
            try {
                redisCounterService.incrementPortfolioArticle(portfolioId);
            } catch (Exception e) {
                log.error("更新 Redis 作品集文章计数时出错: {}", e.getMessage());
            }
        }

        if (isNewArticle) {
            articleMapper.insert(article);
        } else {
            articleMapper.updateById(article);
        }

        evictDetailCache(article.getArticleId(), article.getSlug());
        try {
            articlePublishHelper.processArticlePublishOperations(article, requestDTO, userId, isNewArticle);
        } catch (Exception e) {
            log.error("文章发布后续操作处理失败: articleId={}", article.getArticleId(), e);
        }

        enqueueOutboxOrFallbackEvent(userId, article.getArticleId(), article.getSyncVersion(), false,
                article.getTitle(), article.getContent());

        return this.getArticleBySlug(article.getSlug());
    }

    @Override
    @Transactional
    public ArticleDetailsDTO updateArticle(int articleId, ArticlePublishRequestDTO requestDTO, long userId) {
        Article existingArticle = articleMapper.selectById(articleId);
        if (existingArticle == null || !existingArticle.getUserId().equals(userId)) {
            throw new RuntimeException("文章不存在或不属于当前用户");
        }

        existingArticle.setTitle(requestDTO.getTitle());
        existingArticle.setContent(requestDTO.getContent());
        existingArticle.setExcerpt(requestDTO.getExcerpt());
        if (requestDTO.getCoverImg() != null) {
            existingArticle.setBackgroundUrl(requestDTO.getCoverImg());
        }
        if (requestDTO.getAllowComments() != null) {
            existingArticle.setAllowComments(requestDTO.getAllowComments() ? 1 : 0);
        }
        existingArticle.setGmtModified(LocalDateTime.now());
        existingArticle.setViewCount(null);
        existingArticle.setLikes(null);
        long nextVersion = (existingArticle.getSyncVersion() != null ? existingArticle.getSyncVersion() : 1L) + 1L;
        existingArticle.setSyncVersion(nextVersion);

        Integer oldPortfolioId = existingArticle.getPortfolioId();
        if (requestDTO.getPortfolioName() != null && !requestDTO.getPortfolioName().isEmpty()) {
            Portfolio portfolio = portfolioService.selectOrCreatePortfolio(requestDTO.getPortfolioName(), userId);
            existingArticle.setPortfolioId(portfolio.getId());
            portfolioService.updatePortfolioGmt(portfolio.getId(), userId);
            if (!java.util.Objects.equals(oldPortfolioId, portfolio.getId())) {
                try {
                    if (oldPortfolioId != null) {
                        redisCounterService.decrementPortfolioArticle(oldPortfolioId);
                    }
                    redisCounterService.incrementPortfolioArticle(portfolio.getId());
                } catch (Exception e) {
                    log.error("更新 Redis 作品集文章计数时出错: {}", e.getMessage());
                }
            }
        } else {
            existingArticle.setPortfolioId(null);
            if (oldPortfolioId != null) {
                try {
                    redisCounterService.decrementPortfolioArticle(oldPortfolioId);
                } catch (Exception e) {
                    log.error("更新 Redis 作品集文章计数时出错: {}", e.getMessage());
                }
            }
        }

        existingArticle.setStatus(Article.ArticleStatus.published);
        articleMapper.updateById(existingArticle);
        evictDetailCache(articleId, existingArticle.getSlug());

        try {
            articlePublishHelper.processArticlePublishOperations(existingArticle, requestDTO, userId, false);
        } catch (Exception e) {
            log.error("文章更新后续操作处理失败: articleId={}", articleId, e);
        }

        enqueueOutboxOrFallbackEvent(userId, articleId, nextVersion, false,
                existingArticle.getTitle(), existingArticle.getContent());

        return getArticleBySlug(existingArticle.getSlug());
    }

    @Override
    @Transactional
    public ArticleDetailsDTO deleteArticleById(int articleId, long userId) {
        Article article = articleMapper.selectById(articleId);
        if (article == null) {
            throw new RuntimeException("文章不存在");
        }
        if (!article.getUserId().equals(userId)) {
            throw new RuntimeException("无权限删除此文章");
        }

        try {
            redisPopularArticleService.removeArticleExcerpt(articleId);
        } catch (Exception e) {
            log.error("删除文章摘要缓存失败: articleId={}", articleId, e);
        }

        evictDetailCache(articleId, article.getSlug());

        int result = articleMapper.deleteById(articleId);
        if (result == 0) {
            throw new RuntimeException("删除文章失败");
        }
        long deleteVersion = (article.getSyncVersion() != null ? article.getSyncVersion() : 1L) + 1L;
        enqueueOutboxOrFallbackEvent(userId, articleId, deleteVersion, true, null, null);

        try {
            redisCounterService.decrementUserArticle(userId);
            if (article.getPortfolioId() != null) {
                redisCounterService.decrementPortfolioArticle(article.getPortfolioId());
            }
        } catch (Exception e) {
            log.error("更新 Redis 计数器时出错: {}", e.getMessage());
        }

        redisClearCacheService.clearArticleRelatedCaches(article);
        redisClearCacheService.clearAllTagListCaches();
        return articleDtoAssembler.convertToArticleDetailsDTO(article);
    }

    @Override
    @Transactional(readOnly = true)
    public int countArticlesByUserId(long id) {
        try {
            int articleCount = redisCounterService.getUserArticleCount(id);
            if (!redisCounterService.existsUserArticleCount(id)) {
                Integer dbCount = articleMapper.countArticlesByUserId(id);
                articleCount = dbCount != null ? dbCount : 0;
                redisCounterService.setUserArticleCount(id, articleCount);
            }
            return articleCount;
        } catch (Exception e) {
            log.error("获取用户 {} 文章数量时出错: {}", id, e.getMessage());
            return articleMapper.countArticlesByUserId(id);
        }
    }

    @Override
    @Transactional
    public void setArticleFeatured(int articleId, boolean isFeatured, User.UserRole role) {
        if (role != User.UserRole.admin) {
            throw new SecurityException("仅管理员可设置精选文章");
        }
        Article article = articleMapper.selectById(articleId);
        if (article == null) {
            throw new RuntimeException("文章不存在");
        }

        article.setFeatured(isFeatured);
        article.setGmtModified(LocalDateTime.now());
        articleMapper.updateById(article);
        evictDetailCache(articleId, article.getSlug());
    }

    @Override
    @Transactional
    public ArticleDetailsDTO saveDraft(Integer articleId, ArticlePublishRequestDTO requestDTO, Long userId) {
        Article article;
        boolean isNewArticle = false;

        if (articleId == null) {
            article = new Article();
            isNewArticle = true;
        } else {
            article = articleMapper.selectById(articleId);
            if (article == null || !article.getUserId().equals(userId)) {
                throw new RuntimeException("草稿不存在或不属于当前用户");
            }
        }

        boolean wasPublished = !isNewArticle && article.getStatus() == Article.ArticleStatus.published;
        article.setTitle(requestDTO.getTitle());
        article.setContent(requestDTO.getContent());
        article.setExcerpt(requestDTO.getExcerpt());
        if (requestDTO.getCoverImg() != null) {
            article.setBackgroundUrl(requestDTO.getCoverImg());
        }
        if (requestDTO.getAllowComments() != null) {
            article.setAllowComments(requestDTO.getAllowComments() ? 1 : 0);
        }
        article.setUserId(userId);
        article.setGmtModified(LocalDateTime.now());
        if (isNewArticle) {
            article.setGmtCreate(LocalDateTime.now());
            article.setSlug(articlePublishHelper.createUniqueSlug(requestDTO.getTitle()));
        }
        long nextVersion = (article.getSyncVersion() != null ? article.getSyncVersion() : 0L) + 1L;
        article.setSyncVersion(nextVersion);
        article.setStatus(Article.ArticleStatus.draft);

        if (isNewArticle) {
            articleMapper.insert(article);
        } else {
            articleMapper.updateById(article);
        }

        if (wasPublished) {
            evictDetailCache(article.getArticleId(), article.getSlug());
            redisClearCacheService.clearArticleRelatedCaches(article);
            enqueueOutboxOrFallbackEvent(userId, article.getArticleId(), nextVersion, true, null, null);
        }

        redisClearCacheService.clearUserDraftCaches(userId);
        // 不再调用 getArticleBySlug，彻底杜绝草稿进入公开详情缓存与 ES 搜索索引
        return articleDtoAssembler.convertToArticleDetailsDTO(article);
    }

    @Override
    @Transactional(readOnly = true)
    public ArticleDetailsDTO selectDraftById(int articleId) {
        QueryWrapper<Article> wrapper = new QueryWrapper<>();
        wrapper.eq("article_id", articleId).eq("deleted", 0);
        Article article = articleMapper.selectOne(wrapper);
        if (article == null) {
            return null;
        }
        ArticleDetailsDTO detailsDTO = new ArticleDetailsDTO();
        BeanUtils.copyProperties(article, detailsDTO);
        return detailsDTO;
    }

    @Override
    @Transactional(readOnly = true)
    public ArticleDetailsDTO selectDraftById(int articleId, long userId) {
        QueryWrapper<Article> wrapper = new QueryWrapper<>();
        wrapper.eq("article_id", articleId)
                .eq("user_id", userId)
                .eq("status", Article.ArticleStatus.draft)
                .eq("deleted", 0);
        Article article = articleMapper.selectOne(wrapper);
        if (article == null) {
            return null;
        }
        return articleDtoAssembler.convertToArticleDetailsDTO(article);
    }

    private void enqueueOutboxOrFallbackEvent(
            Long userId, int articleId, long entityVersion, boolean deleteEvent, String title, String content) {
        if (syncOutboxService != null) {
            syncOutboxService.enqueueArticleSync(userId, articleId, entityVersion, deleteEvent);
            return;
        }
        if (deleteEvent) {
            try {
                articleRepository.deleteById(articleId);
            } catch (Exception e) {
                log.warn("Elasticsearch 删除文章索引失败（已降级忽略）: articleId={}, err={}", articleId, e.getMessage());
            }
            if (eventPublisher != null) {
                eventPublisher.publishEvent(new ArticleKnowledgeSyncListener.ArticleDeleteEvent(userId, articleId));
            }
        } else if (eventPublisher != null) {
            eventPublisher.publishEvent(new ArticleKnowledgeSyncListener.ArticleSyncEvent(userId, articleId, title, content));
        }
    }

    @Override
    public int getFavoriteCount(int articleId) {
        if (isNoCacheMode()) {
            return favoriteMapper.countArticlesFavorited(articleId);
        }
        if (isTwoLevelCacheEnabled()) {
            Integer snap = localFavoriteCountSnapshot.getIfPresent(articleId);
            if (snap != null) {
                return snap;
            }
        }
        try {
            int favoriteCount = redisCounterService.getArticleFavoriteCount(articleId);
            if (!redisCounterService.existsArticleFavoriteCount(articleId)) {
                int dbCount = favoriteMapper.countArticlesFavorited(articleId);
                redisCounterService.setArticleFavoriteCount(articleId, dbCount);
                if (isTwoLevelCacheEnabled()) {
                    localFavoriteCountSnapshot.put(articleId, dbCount);
                }
                return dbCount;
            }
            if (isTwoLevelCacheEnabled()) {
                localFavoriteCountSnapshot.put(articleId, favoriteCount);
            }
            return favoriteCount;
        } catch (Exception e) {
            log.error("获取文章 {} 收藏数时出错: {}", articleId, e.getMessage());
            return favoriteMapper.countArticlesFavorited(articleId);
        }
    }

    @Override
    public LocalDateTime getArticleGmtModified(int articleId) {
        Article article = articleMapper.selectById(articleId);
        return article != null ? article.getGmtModified() : null;
    }

    public String createUniqueSlug(String title) {
        return articlePublishHelper.createUniqueSlug(title);
    }

    private void evictDetailCache(Integer articleId, String slug) {
        Cache detailCache = cacheManager != null ? cacheManager.getCache("articles::detail") : null;
        if (detailCache != null) {
            if (slug != null) {
                detailCache.evict(slug);
            }
            if (articleId != null) {
                detailCache.evict(String.valueOf(articleId));
            }
        }
    }
}

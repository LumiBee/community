package com.lumibee.hive.service.support;

import com.lumibee.hive.config.SlugGenerator;
import com.lumibee.hive.dto.ArticleExcerptDTO;
import com.lumibee.hive.dto.ArticlePublishRequestDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.UserMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.model.Tag;
import com.lumibee.hive.model.User;
import com.lumibee.hive.rag.ArticleKnowledgeSyncListener;
import com.lumibee.hive.service.ArticleRepository;
import com.lumibee.hive.service.RedisClearCacheService;
import com.lumibee.hive.service.RedisCounterService;
import com.lumibee.hive.service.RedisPopularArticleService;
import com.lumibee.hive.service.TagService;
import com.lumibee.hive.service.UserService;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 文章发布/更新后的异步副作用与索引/缓存/标签同步协作者。
 */
@Component
@Log4j2
public class ArticlePublishHelper {

    @Autowired
    private ArticleMapper articleMapper;
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private TagService tagService;
    @Autowired
    private UserService userService;
    @Autowired
    private ArticleRepository articleRepository;
    @Autowired
    private RedisClearCacheService redisClearCacheService;
    @Autowired
    private RedisCounterService redisCounterService;
    @Autowired
    private RedisPopularArticleService redisPopularArticleService;
    @Autowired
    private ArticleDtoAssembler articleDtoAssembler;
    @Autowired(required = false)
    private ApplicationEventPublisher eventPublisher;

    public String createUniqueSlug(String title) {
        String baseSlug = SlugGenerator.generateSlug(title);
        if (baseSlug.isEmpty()) {
            baseSlug = "article-" + System.currentTimeMillis();
        }

        String potentialSlug = baseSlug;
        int count = 0;
        while (articleMapper.selectBySlug(potentialSlug)) {
            potentialSlug = potentialSlug + "-" + count++;
        }
        return potentialSlug;
    }

    public void processArticlePublishOperations(
            Article article,
            ArticlePublishRequestDTO requestDTO,
            Long userId,
            boolean isNewArticle) {
        Integer articleId = article.getArticleId();

        processCacheUpdateOperations(article, requestDTO, userId, isNewArticle);
        processSearchSyncOperations(article, requestDTO, userId);

        if (requestDTO.getTagsName() != null && !requestDTO.getTagsName().isEmpty()) {
            processTagSyncOperations(articleId, requestDTO.getTagsName());
        }

        userService.changePoints(userId, 5, "用户新发布了一篇文章");

        if (eventPublisher != null && article.getStatus() == Article.ArticleStatus.published) {
            eventPublisher.publishEvent(new ArticleKnowledgeSyncListener.ArticleSyncEvent(
                    userId, article.getArticleId(), article.getTitle(), article.getContent()));
        }
    }

    public void processCacheUpdateOperations(
            Article article,
            ArticlePublishRequestDTO requestDTO,
            Long userId,
            boolean isNewArticle) {
        Integer articleId = article.getArticleId();

        if (isNewArticle) {
            redisCounterService.incrementUserArticle(userId);
        }
        if (requestDTO.getPortfolioName() != null && !requestDTO.getPortfolioName().isEmpty()) {
            redisCounterService.incrementPortfolioArticle(article.getPortfolioId());
        }

        redisPopularArticleService.updateArticlePopularity(articleId, 0, 0, 0, article.getGmtCreate());

        try {
            ArticleExcerptDTO articleExcerpt = articleDtoAssembler.convertToExcerptDTO(article);
            redisPopularArticleService.syncPopularArticleCache(articleExcerpt);
            log.debug("同步文章摘要缓存成功: articleId={}", articleId);
        } catch (Exception e) {
            log.error("同步文章摘要缓存失败: articleId={}", articleId, e);
        }

        redisClearCacheService.clearHomepageArticleCaches();
        redisClearCacheService.clearUserArticleCaches(userId);
    }

    public void processSearchSyncOperations(Article article, ArticlePublishRequestDTO requestDTO, Long userId) {
        try {
            User user = userMapper.selectById(userId);
            if (user == null) {
                log.warn("用户不存在，跳过搜索同步: userId={}", userId);
                return;
            }

            ArticleDocument searchDoc = new ArticleDocument();
            searchDoc.setId(article.getArticleId());
            searchDoc.setTitle(requestDTO.getTitle());
            searchDoc.setContent(requestDTO.getContent());
            searchDoc.setExcerpt(requestDTO.getExcerpt());
            searchDoc.setSlug(article.getSlug());
            searchDoc.setLikes(article.getLikes());
            searchDoc.setViewCount(article.getViewCount());
            searchDoc.setUserId(userId);
            searchDoc.setUserName(user.getName());
            searchDoc.setAvatarUrl(user.getAvatarUrl());
            searchDoc.setGmtModified(article.getGmtModified() != null ? article.getGmtModified().toString() : null);
            searchDoc.setBackgroundUrl(article.getBackgroundUrl());

            articleRepository.save(searchDoc);
            log.info("搜索同步操作处理完成: articleId={}, title={}", article.getArticleId(), requestDTO.getTitle());
        } catch (Exception e) {
            log.error("搜索同步操作处理失败: articleId={}", article.getArticleId(), e);
        }
    }

    public void processTagSyncOperations(Integer articleId, List<String> tagNames) {
        try {
            if (tagNames == null || tagNames.isEmpty()) {
                log.info("标签列表为空，跳过标签同步: articleId={}", articleId);
                return;
            }

            articleMapper.deleteArticleTagByArticleId(articleId);
            Set<Tag> tags = tagService.selectOrCreateTags(tagNames);
            for (Tag tag : tags) {
                if (tag != null) {
                    tagService.insertTagArticleRelation(articleId, tag.getTagId());
                }
            }

            log.info("标签同步操作处理完成: articleId={}, tagNames={}", articleId, tagNames);
            redisClearCacheService.clearAllTagListCaches();
        } catch (Exception e) {
            log.error("标签同步操作处理失败: articleId={}, tagNames={}", articleId, tagNames, e);
        }
    }
}

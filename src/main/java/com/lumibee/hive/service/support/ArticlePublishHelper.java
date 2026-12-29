package com.lumibee.hive.service.support;

import com.lumibee.hive.config.SlugGenerator;
import com.lumibee.hive.dto.ArticleExcerptDTO;
import com.lumibee.hive.dto.ArticlePublishRequestDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.CommentMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.Comments;
import com.lumibee.hive.model.Tag;
import com.lumibee.hive.service.RedisClearCacheService;
import com.lumibee.hive.service.RedisCounterService;
import com.lumibee.hive.service.RedisPopularArticleService;
import com.lumibee.hive.service.TagService;
import com.lumibee.hive.service.UserService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 文章发布/更新后的缓存、热门榜与标签协作者。
 * ES 全文与 RAG 知识库同步统一交由 Transactional Outbox 事务表持久化投递。
 */
@Component
@Log4j2
public class ArticlePublishHelper {

    @Autowired
    private ArticleMapper articleMapper;
    @Autowired(required = false)
    private CommentMapper commentMapper;
    @Autowired
    private TagService tagService;
    @Autowired
    private UserService userService;
    @Autowired
    private RedisClearCacheService redisClearCacheService;
    @Autowired
    private RedisCounterService redisCounterService;
    @Autowired
    private RedisPopularArticleService redisPopularArticleService;
    @Autowired
    private ArticleDtoAssembler articleDtoAssembler;

    public String createUniqueSlug(String title) {
        String baseSlug = SlugGenerator.generateSlug(title);
        if (baseSlug.isEmpty()) {
            baseSlug = "article-" + System.currentTimeMillis();
        }

        String potentialSlug = baseSlug;
        int count = 0;
        while (articleMapper.selectBySlug(potentialSlug)) {
            count++;
            potentialSlug = baseSlug + "-" + count;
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
        processTagSyncOperations(articleId, requestDTO.getTagsName());

        // 仅在首次发布时发放积分（数据库 points_awarded 条件更新保证幂等）
        if (isNewArticle && article.getStatus() == Article.ArticleStatus.published) {
            try {
                int awarded = articleMapper.markPointsAwarded(articleId);
                if (awarded > 0) {
                    userService.changePoints(userId, 5, "用户首次发布文章");
                }
            } catch (Exception e) {
                log.debug("首次发布积分发放跳过: articleId={}, err={}", articleId, e.getMessage());
            }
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
            redisPopularArticleService.updateArticlePopularity(articleId, 0, 0, 0, article.getGmtCreate());
        } else {
            try {
                int viewCount = redisCounterService.getArticleViewCount(articleId);
                int likeCount = redisCounterService.existsArticleLikeCount(articleId)
                        ? redisCounterService.getArticleLikeCount(articleId)
                        : (articleMapper.countLikes(articleId) != null ? articleMapper.countLikes(articleId) : 0);
                int commentCount = 0;
                if (commentMapper != null) {
                    Long count = commentMapper.selectCount(new LambdaQueryWrapper<Comments>()
                            .eq(Comments::getArticleId, articleId)
                            .eq(Comments::getDeleted, 0));
                    commentCount = count != null ? count.intValue() : 0;
                }
                redisPopularArticleService.updateArticlePopularity(
                        articleId, viewCount, likeCount, commentCount, article.getGmtCreate());
            } catch (Exception e) {
                log.debug("更新文章热度分数跳过: articleId={}, err={}", articleId, e.getMessage());
            }
        }

        try {
            ArticleExcerptDTO articleExcerpt = articleDtoAssembler.convertToExcerptDTO(article);
            redisPopularArticleService.syncPopularArticleCache(articleExcerpt);
        } catch (Exception e) {
            log.error("同步文章摘要缓存失败: articleId={}", articleId, e);
        }

        redisClearCacheService.clearHomepageArticleCaches();
        redisClearCacheService.clearUserArticleCaches(userId);
    }

    public void processTagSyncOperations(Integer articleId, List<String> tagNames) {
        try {
            articleMapper.deleteArticleTagByArticleId(articleId);
            if (tagNames != null && !tagNames.isEmpty()) {
                Set<Tag> tags = tagService.selectOrCreateTags(tagNames);
                for (Tag tag : tags) {
                    if (tag != null) {
                        tagService.insertTagArticleRelation(articleId, tag.getTagId());
                    }
                }
            }
            redisClearCacheService.clearArticleTagsCaches(articleId);
            redisClearCacheService.clearAllTagListCaches();
        } catch (Exception e) {
            log.error("标签同步操作处理失败: articleId={}, tagNames={}", articleId, tagNames, e);
        }
    }
}

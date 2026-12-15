package com.lumibee.hive.service.support;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.lumibee.hive.dto.ArticleDetailsDTO;
import com.lumibee.hive.dto.ArticleExcerptDTO;
import com.lumibee.hive.dto.DraftDTO;
import com.lumibee.hive.dto.PortfolioDTO;
import com.lumibee.hive.dto.TagDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.PortfolioMapper;
import com.lumibee.hive.mapper.UserMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.Portfolio;
import com.lumibee.hive.model.Tag;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.RedisCounterService;
import com.lumibee.hive.service.TagService;
import com.lumibee.hive.service.UserService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 文章领域 DTO 组装与 Redis 计数器批量水合组件。
 */
@Component
public class ArticleDtoAssembler {

    @Autowired
    private ArticleMapper articleMapper;
    @Autowired
    private PortfolioMapper portfolioMapper;
    @Autowired
    private UserMapper userMapper;
    @Autowired
    private UserService userService;
    @Autowired
    private TagService tagService;
    @Autowired
    private RedisCounterService redisCounterService;
    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    public ArticleDetailsDTO convertToArticleDetailsDTO(Article article) {
        if (article == null) {
            return null;
        }
        ArticleDetailsDTO dto = new ArticleDetailsDTO();
        BeanUtils.copyProperties(article, dto);

        User user = userMapper.selectById(article.getUserId());
        if (user != null) {
            dto.setUserId(user.getId());
            dto.setUserName(user.getName());
            dto.setAvatarUrl(user.getAvatarUrl());
        }

        Portfolio portfolio = article.getPortfolioId() != null
                ? portfolioMapper.selectById(article.getPortfolioId())
                : null;
        dto.setPortfolio(convertToPortfolioDTO(portfolio));

        List<Tag> tags = tagService.selectTagsByArticleId(article.getArticleId());
        if (tags != null && !tags.isEmpty()) {
            dto.setTags(tags.stream().map(this::convertToTagDTO).collect(Collectors.toList()));
        }
        return dto;
    }

    public ArticleExcerptDTO convertToExcerptDTO(Article article) {
        ArticleExcerptDTO dto = new ArticleExcerptDTO();
        BeanUtils.copyProperties(article, dto);

        User user = userMapper.selectById(article.getUserId());
        if (user != null) {
            dto.setUserName(user.getName());
            dto.setAvatarUrl(user.getAvatarUrl());
        }
        return dto;
    }

    public PortfolioDTO convertToPortfolioDTO(Portfolio portfolio) {
        if (portfolio == null) {
            return null;
        }
        PortfolioDTO dto = new PortfolioDTO();
        BeanUtils.copyProperties(portfolio, dto);
        return dto;
    }

    public TagDTO convertToTagDTO(Tag tag) {
        if (tag == null) {
            return null;
        }
        TagDTO dto = new TagDTO();
        BeanUtils.copyProperties(tag, dto);
        return dto;
    }

    public DraftDTO convertToDraftDTO(Article article) {
        DraftDTO dto = new DraftDTO();
        BeanUtils.copyProperties(article, dto);
        return dto;
    }

    public Page<ArticleExcerptDTO> buildArticleExcerptPage(
            long pageNum,
            long pageSize,
            Page<Article> articlePageRequest,
            LambdaQueryWrapper<Article> queryWrapper) {
        Page<Article> articlePage = articleMapper.selectPage(articlePageRequest, queryWrapper);
        List<Article> articles = articlePage.getRecords();

        Map<Integer, Integer> viewCounts = batchGetViewCountsFromRedis(articles);
        Map<Integer, Integer> likeCounts = batchGetLikeCountsFromRedis(articles);

        List<Long> userIds = articles.stream()
                .map(Article::getUserId)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        Map<Long, User> userMap = userIds.isEmpty()
                ? Collections.emptyMap()
                : userService.selectByIds(userIds).stream()
                        .filter(Objects::nonNull)
                        .collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));

        List<ArticleExcerptDTO> articleDTOList = articles.stream()
                .map(article -> {
                    ArticleExcerptDTO dto = new ArticleExcerptDTO();
                    BeanUtils.copyProperties(article, dto);

                    Integer viewCount = viewCounts.get(article.getArticleId());
                    if (viewCount != null) {
                        dto.setViewCount(viewCount);
                    }
                    Integer likeCount = likeCounts.get(article.getArticleId());
                    if (likeCount != null) {
                        dto.setLikes(likeCount);
                    }
                    User user = userMap.get(article.getUserId());
                    if (user != null) {
                        dto.setUserName(user.getName());
                        dto.setAvatarUrl(user.getAvatarUrl());
                    }
                    return dto;
                })
                .collect(Collectors.toList());

        Page<ArticleExcerptDTO> articleDTOPage = new Page<>(pageNum, pageSize);
        articleDTOPage.setRecords(articleDTOList);
        articleDTOPage.setTotal(articlePage.getTotal());
        articleDTOPage.setCurrent(articlePage.getCurrent());
        articleDTOPage.setSize(articlePage.getSize());
        return articleDTOPage;
    }

    public Map<Integer, Integer> batchGetViewCountsFromRedis(List<Article> articles) {
        return batchGetCounterFromRedis(articles, "hive::counter::article::view::", true);
    }

    public Map<Integer, Integer> batchGetLikeCountsFromRedis(List<Article> articles) {
        return batchGetCounterFromRedis(articles, "hive::counter::article::like::", false);
    }

    private Map<Integer, Integer> batchGetCounterFromRedis(
            List<Article> articles, String prefix, boolean isViewCounter) {
        Map<Integer, Integer> counts = new HashMap<>();
        if (articles == null || articles.isEmpty()) {
            return counts;
        }
        List<String> keys = articles.stream()
                .map(article -> prefix + article.getArticleId())
                .collect(Collectors.toList());
        List<Object> values = redisTemplate.opsForValue().multiGet(keys);

        for (int i = 0; i < articles.size(); i++) {
            Article article = articles.get(i);
            Object value = values != null && i < values.size() ? values.get(i) : null;
            if (value != null) {
                counts.put(article.getArticleId(), Integer.parseInt(value.toString()));
            } else {
                Integer fallback = isViewCounter ? article.getViewCount() : article.getLikes();
                counts.put(article.getArticleId(), fallback != null ? fallback : 0);
            }
        }
        return counts;
    }

    public void hydrateArticleCounters(Article article) {
        int likeCount;
        if (!redisCounterService.existsArticleLikeCount(article.getArticleId())) {
            likeCount = article.getLikes() != null ? article.getLikes() : 0;
            redisCounterService.setArticleLikeCount(article.getArticleId(), likeCount);
        } else {
            likeCount = redisCounterService.getArticleLikeCount(article.getArticleId());
        }
        article.setLikes(likeCount);

        int currentViewCount;
        if (redisCounterService.existsArticleViewCount(article.getArticleId())) {
            currentViewCount = redisCounterService.getArticleViewCount(article.getArticleId());
        } else {
            currentViewCount = article.getViewCount() != null ? article.getViewCount() : 0;
        }
        article.setViewCount(currentViewCount);
    }
}

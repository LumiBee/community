package com.lumibee.hive.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.lumibee.hive.model.Article;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class ArticleDetailsDTO {
    private Integer articleId;
    private String title;
    private String slug;
    private String content;
    private String excerpt;
    private Article.ArticleStatus status;
    private Integer portfolioId;
    private LocalDateTime gmtModified;
    private Integer viewCount;
    private Integer likes;
    private Integer favoriteCount;

    private Long userId;
    private String userName;
    private String avatarUrl;
    private String userBio;
    private Integer userArticleCount;
    private Integer userFollowersCount;
    private Integer userFollowingCount;
    private String backgroundUrl;
    private PortfolioDTO portfolio;
    private List<TagDTO> tags;

    @JsonProperty("liked")
    private boolean isLiked;
    @JsonProperty("isFollowed")
    private boolean isFollowed;
    @JsonProperty("favorited")
    private boolean isFavorited;

    /**
     * 生成请求级浅拷贝视图，避免对 L1 堆内共享缓存对象执行请求态原地修改引发跨用户状态污染。
     */
    public ArticleDetailsDTO copyView() {
        ArticleDetailsDTO copy = new ArticleDetailsDTO();
        copy.articleId = this.articleId;
        copy.title = this.title;
        copy.slug = this.slug;
        copy.content = this.content;
        copy.excerpt = this.excerpt;
        copy.status = this.status;
        copy.portfolioId = this.portfolioId;
        copy.gmtModified = this.gmtModified;
        copy.viewCount = this.viewCount;
        copy.likes = this.likes;
        copy.favoriteCount = this.favoriteCount;
        copy.userId = this.userId;
        copy.userName = this.userName;
        copy.avatarUrl = this.avatarUrl;
        copy.userBio = this.userBio;
        copy.userArticleCount = this.userArticleCount;
        copy.userFollowersCount = this.userFollowersCount;
        copy.userFollowingCount = this.userFollowingCount;
        copy.backgroundUrl = this.backgroundUrl;
        copy.portfolio = this.portfolio;
        copy.tags = this.tags != null ? new ArrayList<>(this.tags) : null;
        copy.isLiked = this.isLiked;
        copy.isFollowed = this.isFollowed;
        copy.isFavorited = this.isFavorited;
        return copy;
    }
}

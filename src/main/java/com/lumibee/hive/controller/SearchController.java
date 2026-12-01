package com.lumibee.hive.controller;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.service.ArticleRepository;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.log4j.Log4j2;

@RestController
@RequestMapping("/search")
@Tag(name = "搜索管理", description = "搜索相关的 API 接口")
@Log4j2
public class SearchController {

    @Autowired(required = false)
    private ArticleRepository articleRepository;

    @Autowired(required = false)
    private ArticleMapper articleMapper;

    @GetMapping
    @Operation(summary = "搜索文章", description = "根据查询关键词搜索文章（ES 离线时自动降级到 MySQL 模糊搜索）")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "搜索成功")
    })
    public ResponseEntity<List<ArticleDocument>> search(
            @Parameter(description = "搜索查询关键词") @RequestParam("query") String query) {
        if (query == null || query.isBlank()) {
            return ResponseEntity.ok(Collections.emptyList());
        }
        String trimmed = query.trim();

        if (articleRepository != null) {
            try {
                List<ArticleDocument> searchResults = articleRepository.findByTitleOrContentWithPrefix(trimmed);
                return ResponseEntity.ok(searchResults);
            } catch (Exception e) {
                log.warn("Elasticsearch 搜索不可用，自动降级为 MySQL 模糊查询: {}", e.getMessage());
            }
        }

        if (articleMapper == null) {
            return ResponseEntity.ok(Collections.emptyList());
        }

        QueryWrapper<Article> wrapper = new QueryWrapper<>();
        wrapper.eq("status", "published")
                .eq("deleted", 0)
                .and(w -> w.like("title", trimmed).or().like("excerpt", trimmed))
                .orderByDesc("gmt_modified")
                .last("LIMIT 20");
        List<Article> fallbackArticles = articleMapper.selectList(wrapper);
        List<ArticleDocument> docs = fallbackArticles.stream().map(a -> {
            ArticleDocument doc = new ArticleDocument();
            doc.setId(a.getArticleId());
            doc.setTitle(a.getTitle());
            doc.setExcerpt(a.getExcerpt());
            doc.setSlug(a.getSlug());
            doc.setViewCount(a.getViewCount());
            doc.setLikes(a.getLikes());
            doc.setUserId(a.getUserId());
            doc.setBackgroundUrl(a.getBackgroundUrl());
            doc.setGmtModified(a.getGmtModified() != null ? a.getGmtModified().toString() : null);
            return doc;
        }).collect(Collectors.toList());

        return ResponseEntity.ok(docs);
    }
}

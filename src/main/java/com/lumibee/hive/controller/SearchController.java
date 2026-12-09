package com.lumibee.hive.controller;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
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

    private static final String OVERVIEW_PROMPT = """
            你是 LumiBee 社区的搜索概览助手。请基于下方编号的【站内文章片段】，用简洁客观的中文为用户的问题或关键词提供一份综合概览（150~260字），在对应观点句末标注 [1]、[2] 等出处编号，禁止编造文章未提及的内容。

            【站内文章片段】：
            %s
            """;

    @Autowired(required = false)
    private ArticleRepository articleRepository;

    @Autowired(required = false)
    private ArticleMapper articleMapper;

    @Autowired(required = false)
    private ObjectProvider<ChatClient.Builder> chatClientBuilderProvider;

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
        return ResponseEntity.ok(executeSearch(query.trim()));
    }

    @GetMapping("/overview")
    @Operation(summary = "AI 搜索概览", description = "综合站内匹配度最高的文章生成带出处的 AI 搜索概览")
    public ResponseEntity<Map<String, Object>> searchOverview(
            @Parameter(description = "搜索查询关键词") @RequestParam("query") String query) {
        if (query == null || query.isBlank()) {
            return ResponseEntity.ok(Map.of("query", "", "summary", "", "sources", List.of()));
        }
        String trimmed = query.trim();
        List<ArticleDocument> docs = executeSearch(trimmed);
        if (docs.isEmpty()) {
            return ResponseEntity.ok(Map.of(
                    "query", trimmed,
                    "summary", "暂未检索到与「" + trimmed + "」直接匹配的社区文章，建议更换关键词或使用个人知识库检索。",
                    "sources", List.of()));
        }

        int limit = Math.min(5, docs.size());
        List<Map<String, Object>> sources = new ArrayList<>();
        StringBuilder contextBuilder = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            ArticleDocument doc = docs.get(i);
            String snippet = resolveSnippet(doc);
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("index", i + 1);
            source.put("articleId", doc.getId());
            source.put("title", doc.getTitle());
            source.put("slug", doc.getSlug());
            source.put("excerpt", snippet);
            sources.add(source);

            contextBuilder.append("[").append(i + 1).append("] 《").append(doc.getTitle()).append("》\n")
                    .append(snippet).append("\n\n");
        }

        String summary = synthesizeOverview(trimmed, contextBuilder.toString(), sources);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", trimmed);
        payload.put("summary", summary);
        payload.put("sources", sources);
        return ResponseEntity.ok(payload);
    }

    private List<ArticleDocument> executeSearch(String trimmed) {
        if (articleRepository != null) {
            try {
                List<ArticleDocument> searchResults = articleRepository.findByTitleOrContentWithPrefix(trimmed);
                if (searchResults != null) {
                    return searchResults;
                }
            } catch (Exception e) {
                log.warn("Elasticsearch 搜索不可用，自动降级为 MySQL 模糊查询: {}", e.getMessage());
            }
        }

        if (articleMapper == null) {
            return Collections.emptyList();
        }

        QueryWrapper<Article> wrapper = new QueryWrapper<>();
        wrapper.eq("status", "published")
                .eq("deleted", 0)
                .and(w -> w.like("title", trimmed).or().like("excerpt", trimmed).or().like("content", trimmed))
                .orderByDesc("gmt_modified")
                .last("LIMIT 20");
        List<Article> fallbackArticles = articleMapper.selectList(wrapper);
        if (fallbackArticles == null) {
            return Collections.emptyList();
        }
        return fallbackArticles.stream().map(a -> {
            ArticleDocument doc = new ArticleDocument();
            doc.setId(a.getArticleId());
            doc.setTitle(a.getTitle());
            doc.setExcerpt(a.getExcerpt());
            doc.setContent(a.getContent());
            doc.setSlug(a.getSlug());
            doc.setViewCount(a.getViewCount());
            doc.setLikes(a.getLikes());
            doc.setUserId(a.getUserId());
            doc.setBackgroundUrl(a.getBackgroundUrl());
            doc.setGmtModified(a.getGmtModified() != null ? a.getGmtModified().toString() : null);
            return doc;
        }).collect(Collectors.toList());
    }

    private String synthesizeOverview(String query, String contextStr, List<Map<String, Object>> sources) {
        ChatClient.Builder builder = chatClientBuilderProvider != null ? chatClientBuilderProvider.getIfAvailable() : null;
        if (builder != null) {
            try {
                String generated = builder.build()
                        .prompt()
                        .system(String.format(OVERVIEW_PROMPT, contextStr))
                        .user("请围绕「" + query + "」生成搜索综合概览")
                        .call()
                        .content();
                if (generated != null && !generated.isBlank()) {
                    return generated.trim();
                }
            } catch (Exception e) {
                log.warn("AI 搜索概览生成降级为摘要聚合: {}", e.getMessage());
            }
        }

        StringBuilder fallback = new StringBuilder("站内共检索到与「" + query + "」相关的精选文章：");
        for (Map<String, Object> src : sources) {
            fallback.append("\n[").append(src.get("index")).append("] 《").append(src.get("title")).append("》");
            String excerpt = String.valueOf(src.getOrDefault("excerpt", ""));
            if (!excerpt.isBlank()) {
                fallback.append("：").append(excerpt.length() > 80 ? excerpt.substring(0, 80) + "..." : excerpt);
            }
        }
        return fallback.toString();
    }

    private String resolveSnippet(ArticleDocument doc) {
        if (doc.getExcerpt() != null && !doc.getExcerpt().isBlank()) {
            return doc.getExcerpt().trim();
        }
        if (doc.getContent() != null && !doc.getContent().isBlank()) {
            String cleaned = doc.getContent().replaceAll("\\s+", " ").trim();
            return cleaned.length() > 360 ? cleaned.substring(0, 360) + "..." : cleaned;
        }
        return "暂无摘要";
    }
}

package com.lumibee.hive.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.lumibee.hive.dto.ArticleDetailsDTO;
import com.lumibee.hive.dto.ArticleExcerptDTO;
import com.lumibee.hive.dto.TagDTO;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.ArticleService;
import com.lumibee.hive.service.TagService;
import com.lumibee.hive.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@Tag(name = "首页管理", description = "首页相关的 API 接口")
public class IndexController {

    private static final long MAX_PAGE_SIZE = 50;

    @Autowired private ArticleService articleService;
    @Autowired private TagService tagService;
    @Autowired private UserService userService;

    @GetMapping("/")
    public ResponseEntity<Map<String, Object>> rootPath() {
        Map<String, Object> response = new HashMap<>();
        response.put("message", "LumiHive API Server");
        response.put("status", "running");
        return ResponseEntity.ok(response);
    }

    @GetMapping("/publish")
    public ResponseEntity<Map<String, Object>> getPublishData(
            @RequestParam(name = "draftId", required = false) Integer draftId,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = principal != null ? userService.getCurrentUserFromPrincipal(principal) : null;
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("success", false, "message", "请先登录"));
        }

        Map<String, Object> response = new HashMap<>();
        if (draftId != null) {
            ArticleDetailsDTO draft = articleService.selectDraftById(draftId, currentUser.getId());
            if (draft == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("success", false, "message", "草稿不存在或无权访问"));
            }
            response.put("draft", draft);
        }
        return ResponseEntity.ok(response);
    }

    @GetMapping("/home")
    @Operation(summary = "获取首页数据", description = "获取首页需要显示的文章、标签和精选文章数据")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "获取成功")
    })
    public ResponseEntity<Map<String, Object>> getHomeData(
            @Parameter(description = "页码") @RequestParam(name = "page", defaultValue = "1") long pageNum,
            @Parameter(description = "每页数量") @RequestParam(name = "size", defaultValue = "8") long pageSize) {
        long safePage = Math.max(1, pageNum);
        long safeSize = Math.min(Math.max(1, pageSize), MAX_PAGE_SIZE);

        Page<ArticleExcerptDTO> articlePage = articleService.getHomepageArticle(safePage, safeSize);
        List<ArticleExcerptDTO> popularArticles = articleService.getPopularArticles(6);
        List<ArticleExcerptDTO> featuredArticles = articleService.getFeaturedArticles();
        List<TagDTO> allTags = tagService.selectAllTags();

        Map<String, Object> response = new HashMap<>();
        response.put("articles", articlePage);
        response.put("popularArticles", popularArticles);
        response.put("tags", allTags);
        response.put("featuredArticles", featuredArticles);
        return ResponseEntity.ok(response);
    }
}

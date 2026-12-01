package com.lumibee.hive.controller;

import java.security.Principal;
import java.util.List;

import com.lumibee.hive.utils.IpAddressUtil;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;

import com.lumibee.hive.dto.ArticleDetailsDTO;
import com.lumibee.hive.dto.ArticleExcerptDTO;
import com.lumibee.hive.dto.LikeResponse;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.ArticleService;
import com.lumibee.hive.service.UserService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@Tag(name = "文章管理", description = "文章相关的 API 接口")
public class ArticleController {

    @Autowired
    private ArticleService articleService;
    @Autowired
    private UserService userService;

    @PostMapping("/article/{articleId}/like")
    @Operation(summary = "切换文章点赞状态", description = "用户点赞或取消点赞文章")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "操作成功"),
            @ApiResponse(responseCode = "401", description = "用户未认证")
    })
    public ResponseEntity<LikeResponse> toggleLike(
            @Parameter(description = "文章ID") @PathVariable("articleId") int articleId,
            @AuthenticationPrincipal Principal principal) {

        // 获取当前用户
        User user = userService.getCurrentUserFromPrincipal(principal);
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        // 调用服务层方法切换点赞状态（Service 层已处理 Redis 操作）
        LikeResponse response = articleService.toggleLike(user.getId(), articleId);

        return ResponseEntity.ok(response);
    }

    /**
     * 获取热门文章API
     */
    @GetMapping("/articles/popular")
    @ResponseBody
    @Operation(summary = "获取热门文章", description = "根据浏览量等指标获取热门文章列表")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "获取成功")
    })
    public ResponseEntity<List<ArticleExcerptDTO>> getPopularArticles(
            @Parameter(description = "限制返回数量，默认6篇") @RequestParam(name = "limit", defaultValue = "6") int limit) {
        List<ArticleExcerptDTO> popularArticles = articleService.getPopularArticles(limit);
        return ResponseEntity.ok(popularArticles);
    }

    /**
     * 获取精选文章API
     */
    @GetMapping("/articles/featured")
    @ResponseBody
    @Operation(summary = "获取精选文章", description = "获取系统精选的文章列表")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "获取成功")
    })
    public ResponseEntity<List<ArticleExcerptDTO>> getFeaturedArticles() {
        List<ArticleExcerptDTO> featuredArticles = articleService.getFeaturedArticles();
        return ResponseEntity.ok(featuredArticles);
    }

    /**
     * 通过slug获取文章详情API
     */
    @GetMapping("/article/{slug}")
    @ResponseBody
    @Operation(summary = "通过slug获取文章详情", description = "根据文章的slug获取完整的文章详情信息")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "获取成功"),
            @ApiResponse(responseCode = "404", description = "文章不存在")
    })
    public ResponseEntity<ArticleDetailsDTO> getArticleBySlug(
            @Parameter(description = "文章slug") @PathVariable("slug") String slug,
            @AuthenticationPrincipal Principal principal,
            HttpServletRequest request) {
        // 获取当前用户（可能为null，表示匿名访问）
        User user = userService.getCurrentUserFromPrincipal(principal);
        // 获取请求的IP地址(如果用户名为null，则使用IP地址进行区分)
        String ipAddress = IpAddressUtil.getClientIpAddress(request);

        // 根据 slug 获取文章，传递用户ID（如果用户已登录）,否则传递null
        Long userId = (user != null) ? user.getId() : null;
        ArticleDetailsDTO article = articleService.getArticleBySlug(slug, userId, ipAddress);

        if (article == null) {
            return ResponseEntity.notFound().build();
        }
        // 未发布草稿仅允许作者本人查看，防止越权读取 (IDOR)
        if (article.getStatus() != null
                && article.getStatus() != com.lumibee.hive.model.Article.ArticleStatus.published
                && (user == null || !user.getId().equals(article.getUserId()))) {
            return ResponseEntity.notFound().build();
        }

        // 获取文章的总收藏数
        int favoriteCount = articleService.getFavoriteCount(article.getArticleId());
        article.setFavoriteCount(favoriteCount);

        // 获取文章的编辑时间
        article.setGmtModified(articleService.getArticleGmtModified(article.getArticleId()));

        if (user != null) {
            // 检查用户是否点赞
            boolean isLiked = articleService.isUserLiked(user.getId(), article.getArticleId());
            article.setLiked(isLiked);

            // 判断当前用户是否关注了作者
            boolean followedByCurrentUser = userService.isFollowing(user.getId(), article.getUserId());
            article.setFollowed(followedByCurrentUser);

            // 判断当前用户是否收藏了文章
            boolean favoritedByCurrentUser = userService.isFavoritedByCurrentUser(user.getId(), article.getArticleId());
            article.setFavorited(favoritedByCurrentUser);
        } else {
            // 未登录用户默认未关注和未点赞
            article.setFollowed(false);
            article.setLiked(false);
            article.setFavorited(false);
        }

        return ResponseEntity.ok(article);
    }

    /**
     * 通过ID获取文章详情API
     */
    @GetMapping("/article/id/{articleId}")
    @ResponseBody
    @Operation(summary = "通过ID获取文章详情", description = "根据文章的ID获取完整的文章详情信息")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "获取成功"),
            @ApiResponse(responseCode = "404", description = "文章不存在")
    })
    public ResponseEntity<ArticleDetailsDTO> getArticleById(
            @Parameter(description = "文章ID") @PathVariable("articleId") int articleId,
            @AuthenticationPrincipal Principal principal) {

        // 根据 ID 获取文章
        ArticleDetailsDTO article = articleService.getArticleById(articleId);
        if (article == null) {
            return ResponseEntity.notFound().build();
        }
        // 未发布草稿仅允许作者本人访问，防止未授权遍历 articleId 读取他人草稿 (IDOR)
        if (article.getStatus() != null
                && article.getStatus() != com.lumibee.hive.model.Article.ArticleStatus.published) {
            User currentUser = userService.getCurrentUserFromPrincipal(principal);
            if (currentUser == null || !currentUser.getId().equals(article.getUserId())) {
                return ResponseEntity.notFound().build();
            }
        }
        return ResponseEntity.ok(article);
    }

}

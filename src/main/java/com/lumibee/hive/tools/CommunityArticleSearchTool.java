package com.lumibee.hive.tools;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.service.ArticleRepository;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

/**
 * 社区公开文章检索工具：供 BeeManus Agent 检索站内已发布的博客文章与专栏内容。
 */
public class CommunityArticleSearchTool {

    private final ObjectProvider<ArticleRepository> articleRepositoryProvider;
    private final ObjectProvider<ArticleMapper> articleMapperProvider;

    public CommunityArticleSearchTool(
            ObjectProvider<ArticleRepository> articleRepositoryProvider,
            ObjectProvider<ArticleMapper> articleMapperProvider) {
        this.articleRepositoryProvider = articleRepositoryProvider;
        this.articleMapperProvider = articleMapperProvider;
    }

    @Tool(description = "Search public published technical articles in the LumiBee Hive community by topic or keyword. Returns matching titles, excerpts, view counts, and internal article links.")
    public String searchCommunityArticles(
            @ToolParam(description = "Topic or keyword to search in LumiBee Hive community articles") String query) {
        if (query == null || query.isBlank()) {
            return "搜索关键词不能为空。";
        }
        String trimmed = query.trim();
        ArticleRepository repo = articleRepositoryProvider != null ? articleRepositoryProvider.getIfAvailable() : null;
        if (repo != null) {
            try {
                List<ArticleDocument> hits = repo.findByTitleOrContentWithPrefix(trimmed);
                if (hits != null && !hits.isEmpty()) {
                    return formatEsHits(hits);
                }
            } catch (Exception ignored) {
                // fallback to MySQL
            }
        }

        ArticleMapper mapper = articleMapperProvider != null ? articleMapperProvider.getIfAvailable() : null;
        if (mapper == null) {
            return "社区文章搜索服务暂不可用。";
        }

        QueryWrapper<Article> wrapper = new QueryWrapper<>();
        wrapper.eq("status", "published")
                .eq("deleted", 0)
                .and(w -> w.like("title", trimmed).or().like("excerpt", trimmed))
                .orderByDesc("gmt_modified")
                .last("LIMIT 5");
        List<Article> fallback = mapper.selectList(wrapper);
        if (fallback == null || fallback.isEmpty()) {
            return "LumiBee 社区中暂未找到与「" + trimmed + "」相关的公开文章。";
        }

        StringBuilder sb = new StringBuilder("在 LumiBee 社区中找到以下公开文章：\n\n");
        for (int i = 0; i < fallback.size(); i++) {
            Article a = fallback.get(i);
            sb.append("[").append(i + 1).append("] ").append(a.getTitle())
                    .append("（链接: /article/").append(a.getSlug()).append("）\n");
            if (a.getExcerpt() != null && !a.getExcerpt().isBlank()) {
                sb.append("摘要: ").append(a.getExcerpt().trim()).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    private String formatEsHits(List<ArticleDocument> hits) {
        StringBuilder sb = new StringBuilder("在 LumiBee 社区中找到以下公开文章：\n\n");
        int limit = Math.min(5, hits.size());
        for (int i = 0; i < limit; i++) {
            ArticleDocument doc = hits.get(i);
            sb.append("[").append(i + 1).append("] ").append(doc.getTitle())
                    .append("（链接: /article/").append(doc.getSlug()).append("）\n");
            if (doc.getExcerpt() != null && !doc.getExcerpt().isBlank()) {
                sb.append("摘要: ").append(doc.getExcerpt().trim()).append("\n");
            } else if (doc.getContent() != null && !doc.getContent().isBlank()) {
                String preview = doc.getContent().replaceAll("\\s+", " ").trim();
                sb.append("内容摘录: ")
                        .append(preview.length() > 160 ? preview.substring(0, 160) + "..." : preview)
                        .append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }
}

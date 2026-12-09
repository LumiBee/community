package com.lumibee.hive.rag;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 自适应查询意图路由器（Zero-Latency 规则路由）：
 * - EXACT_TERM：包含精确类名、注解、异常栈或配置标识符，直通混合召回并跳过 LLM 查询改写以压低首字延迟
 * - GLOBAL_SUMMARY：文档全局总结/大纲梳理意图，优先从父级切片表按文档顺序覆盖全篇上下文
 * - SEMANTIC_COMPLEX：多轮指代追问、口语排障或深度概念对比，启用 LLM 指代消解与多视角查询扩展
 */
@Component
public class QueryRouter {

    public enum RouteType {
        EXACT_TERM,
        GLOBAL_SUMMARY,
        SEMANTIC_COMPLEX
    }

    private static final Pattern GLOBAL_SUMMARY_PATTERN = Pattern.compile(
            "(总结|概括|梳理|提炼|综述|大纲|目录|脉络|核心内容|核心观点|主要内容|主要讲了什么|讲了什么|整体介绍|全篇|全文)");
    private static final Pattern DOC_SCOPE_HINT_PATTERN = Pattern.compile(
            "(这篇|这份|该文档|该文章|本文|文档|文章)");
    private static final Pattern CODE_OR_IDENTIFIER_PATTERN = Pattern.compile(
            "(@[A-Za-z_][A-Za-z0-9_]*|[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]+)+|[a-z]+_[a-z0-9_]+|`[^`]+`|[A-Za-z0-9-]+\\.[A-Za-z0-9.-]+)");
    private static final Pattern COMPLEX_REASONING_HINT_PATTERN = Pattern.compile(
            "(为什么|怎么回事|排查|原理|区别|对比|差异|优缺点|如何实现|怎样解决|为什么会)");

    public RouteType route(String question, String fileName, List<String> recentHistory) {
        if (question == null || question.isBlank()) {
            return RouteType.SEMANTIC_COMPLEX;
        }
        boolean hasHistory = recentHistory != null && !recentHistory.isEmpty();
        if (hasHistory) {
            return RouteType.SEMANTIC_COMPLEX;
        }

        String trimmed = question.trim();
        boolean singleDocScoped = fileName != null && !fileName.isBlank();

        if (GLOBAL_SUMMARY_PATTERN.matcher(trimmed).find()
                && (singleDocScoped || DOC_SCOPE_HINT_PATTERN.matcher(trimmed).find())) {
            return RouteType.GLOBAL_SUMMARY;
        }

        boolean hasCodeToken = CODE_OR_IDENTIFIER_PATTERN.matcher(trimmed).find();
        boolean isShortDirectLookup = trimmed.length() <= 36
                && !COMPLEX_REASONING_HINT_PATTERN.matcher(trimmed).find()
                && trimmed.toLowerCase(Locale.ROOT).matches(".*[a-z0-9_@.-]{2,}.*");

        if (hasCodeToken && (trimmed.length() <= 48 || !COMPLEX_REASONING_HINT_PATTERN.matcher(trimmed).find())) {
            return RouteType.EXACT_TERM;
        }
        if (isShortDirectLookup) {
            return RouteType.EXACT_TERM;
        }

        return RouteType.SEMANTIC_COMPLEX;
    }
}

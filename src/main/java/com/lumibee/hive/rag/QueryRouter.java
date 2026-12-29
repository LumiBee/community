package com.lumibee.hive.rag;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自适应查询意图路由器（Zero-Latency 规则路由）：
 * - EXACT_TERM：包含精确类名、注解、异常栈或配置标识符，直通混合召回并跳过 LLM 查询改写以压低首字延迟
 * - GLOBAL_SUMMARY：文档全局总结/大纲梳理意图，优先从父级切片表按文档顺序覆盖全篇上下文
 * - MULTI_HOP：复合多跳问句，零延迟拆解为并行子查询分别召回后在 RRF 融合阶段汇聚
 * - SEMANTIC_COMPLEX：多轮指代追问、口语排障或深度概念对比，启用语义扩展与精排
 */
@Component
public class QueryRouter {

    public enum RouteType {
        EXACT_TERM,
        GLOBAL_SUMMARY,
        MULTI_HOP,
        SEMANTIC_COMPLEX
    }

    private static final Pattern GLOBAL_SUMMARY_PATTERN = Pattern.compile(
            "(总结|概括|梳理|提炼|综述|大纲|目录|脉络|核心内容|核心观点|主要内容|主要讲了什么|讲了什么|整体介绍|全篇|全文)");
    private static final Pattern DOC_SCOPE_HINT_PATTERN = Pattern.compile(
            "(这篇|这份|该文档|该文章|本文|文档|文章)");
    private static final Pattern SPECIFIC_DETAIL_ASK_PATTERN = Pattern.compile(
            "(报错|错误码|异常|参数|配置项|地址|偏移|CRC|寄存器|位域|超时|为什么|原因|怎么修|如何排查)");
    private static final Pattern CODE_OR_IDENTIFIER_PATTERN = Pattern.compile(
            "(@[A-Za-z_][A-Za-z0-9_]*|[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]+)+|[a-z]+_[a-z0-9_]+|`[^`]+`|[A-Za-z0-9-]+\\.[A-Za-z0-9.-]+)");
    private static final Pattern COMPLEX_REASONING_HINT_PATTERN = Pattern.compile(
            "(为什么|怎么回事|排查|原理|区别|对比|差异|优缺点|特点|适用场景|如何|怎样|分别|配合|协同|结合|影响)");
    private static final Pattern MULTI_HOP_TRIGGER_PATTERN = Pattern.compile(
            "(配合|协同|结合|如何.*与.*|怎样.*与.*|分别会对|联动)");
    private static final Pattern TOPIC_PHRASE_PATTERN = Pattern.compile(
            "(@[A-Za-z_][A-Za-z0-9_]*|[A-Za-z][A-Za-z0-9_+.-]{1,28}(?:\\s+[A-Za-z0-9_+.-]{2,20})?|[\\u4e00-\\u9fa5]{2,8}(?:模式|机制|协议|算法|架构|缓存|索引|过滤器链|过滤器|拦截器|加载器|分布式锁|互斥锁|网关|传感器|持久化|重连|哨兵|认证|跨域|向量检索|异步派发))");
    private static final Pattern CLAUSE_SPLIT_PATTERN = Pattern.compile("[，,、；;]");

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
                && (singleDocScoped || DOC_SCOPE_HINT_PATTERN.matcher(trimmed).find())
                && !SPECIFIC_DETAIL_ASK_PATTERN.matcher(trimmed).find()) {
            return RouteType.GLOBAL_SUMMARY;
        }

        if (decomposeMultiHop(trimmed).size() >= 2) {
            return RouteType.MULTI_HOP;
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

    /**
     * 基于规则的无延迟多跳子问题拆解：
     * 针对“结合 A 与 B”“A 和 B 如何配合/分别影响”一类复合问句拆出 2~3 个聚焦子查询，避免多跳检索被单一高频主题独占。
     */
    public List<String> decomposeMultiHop(String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        String trimmed = question.trim();
        boolean hasMultiHopCue = MULTI_HOP_TRIGGER_PATTERN.matcher(trimmed).find();
        if (!hasMultiHopCue) {
            return List.of();
        }

        Set<String> topicPhrases = new LinkedHashSet<>();
        Matcher tm = TOPIC_PHRASE_PATTERN.matcher(trimmed);
        while (tm.find()) {
            String phrase = tm.group().trim();
            if (phrase.length() >= 3 && !isStopPhrase(phrase)) {
                topicPhrases.add(phrase);
            }
        }

        String actionTail = extractActionContext(trimmed);
        Set<String> subQueries = new LinkedHashSet<>();

        String[] clauses = CLAUSE_SPLIT_PATTERN.split(trimmed);
        if (clauses.length >= 2) {
            for (String clause : clauses) {
                String cleaned = clause.trim();
                if (cleaned.length() >= 4 && countTopicMatches(cleaned) >= 1) {
                    String candidate = cleaned.length() <= 14 && !actionTail.isEmpty()
                            ? cleaned + " " + actionTail
                            : cleaned;
                    if (candidate.length() >= 4) {
                        subQueries.add(candidate);
                    }
                }
            }
        }

        if (topicPhrases.size() >= 2) {
            List<String> topics = new ArrayList<>(topicPhrases);
            for (int i = 0; i < topics.size() && subQueries.size() < 3; i++) {
                String topic = topics.get(i);
                String candidate = actionTail.isEmpty() ? topic : topic + " " + actionTail;
                if (candidate.length() >= 4) {
                    subQueries.add(candidate);
                }
            }
        }

        if (subQueries.size() < 2) {
            return List.of();
        }
        return new ArrayList<>(subQueries).subList(0, Math.min(3, subQueries.size()));
    }

    private int countTopicMatches(String text) {
        int count = 0;
        Matcher tm = TOPIC_PHRASE_PATTERN.matcher(text);
        while (tm.find()) {
            if (!isStopPhrase(tm.group().trim())) {
                count++;
            }
        }
        return count;
    }

    private String extractActionContext(String question) {
        for (String marker : List.of("如何", "怎么", "怎样", "分别", "原理", "作用", "区别", "影响")) {
            int idx = question.indexOf(marker);
            if (idx >= 0) {
                String tail = question.substring(idx).replaceAll("[？?。！!]+$", "").trim();
                int stop = tail.indexOf('，');
                if (stop < 0) stop = tail.indexOf(',');
                if (stop < 0) stop = tail.indexOf('；');
                if (stop > 4) {
                    tail = tail.substring(0, stop).trim();
                }
                return tail.length() > 48 ? tail.substring(0, 48).trim() : tail;
            }
        }
        return "";
    }

    private boolean isStopPhrase(String phrase) {
        String lower = phrase.toLowerCase(Locale.ROOT);
        return lower.equals("如何实现") || lower.equals("系统架构") || lower.equals("工作原理");
    }
}

package com.lumibee.hive.rag;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 中文技术领域感知的查询重写器：
 * 1. 保留专有名词、类名、注解与报错码（如 ClassCastException、@DistributedLock、RRF）
 * 2. 结合近期多轮对话历史消解“它 / 该方案 / 这个报错”等指代，生成独立完整的检索问句
 * 3. 输出保持与原问题语言一致（优先中文），避免英文直译漂移
 */
@Component
public class QueryRewriter {

    private static final String SINGLE_TURN_SYSTEM = """
            你是一个技术知识库检索查询优化助手。请将用户的提问改写为更清晰、适合向量与关键词混合检索的独立检索问句。
            要求：
            1. 保持与原问题相同的语言（中文问题输出中文），不要把中文问题翻译成英文。
            2. 完整保留代码标识、类名、注解名、错误码和英文技术术语（如 ClassCastException、Redisson、HNSW）。
            3. 去掉口语寒暄与冗余语气词，不要擅自臆测并添加原问题未提及的具体框架或中间件名称（例如原问题未提 Redis 则不要凭空加入 Redis）。
            4. 只输出改写后的检索问句本身，不要包含解释、前缀或引号，长度不超过 120 字。
            """;

    private static final String MULTI_TURN_SYSTEM = """
            你是一个多轮技术问答的查询指代消解助手。请结合对话历史，把用户当前最新的追问改写为一个语义完整、不依赖上下文即可独立检索的问句。
            要求：
            1. 把“它、这个、该方法、上面说的、那篇”等指代词替换为对话历史中明确提到的具体技术名词或主题。
            2. 保持与原问题相同的语言（中文问题输出中文），完整保留报错码、类名与技术术语。
            3. 如果当前问题本身已独立完整，则只需做轻微检索提纯。
            4. 只输出改写后的独立检索问句本身，不要解释、不加前缀，长度不超过 120 字。
            """;

    private static final String SYMPTOM_EXPANSION_SYSTEM = """
            你是一个计算机与物联网系统故障排查检索专家。用户输入了一句偏口语化的故障现象描述，尚未命中专有技术术语。
            请保留原问题的核心动作与对象词汇，同时补充 2~4 个最可能对应的底层技术机理或专业概念关键词（例如：异步竞态条件、状态未同步、缓存未失效、事务未提交、心跳超时）。
            要求：
            1. 使用中文输出一行简洁检索词（用空格分隔原问题关键词与扩展术语），总长度不超过 80 字。
            2. 不要输出解释说明、序号或引号。
            """;

    private final ChatClient chatClient;

    public QueryRewriter(ChatModel dashScopeChatModel) {
        this.chatClient = ChatClient.builder(dashScopeChatModel).build();
    }

    public String rewriteQuery(String prompt) {
        return rewriteQueryWithHistory(prompt, List.of());
    }

    public String expandSymptomQuery(String question) {
        if (question == null || question.isBlank()) {
            return question;
        }
        String rewritten = chatClient.prompt()
                .system(SYMPTOM_EXPANSION_SYSTEM)
                .user(question)
                .call()
                .content();
        if (rewritten == null || rewritten.isBlank()) {
            return question;
        }
        String cleaned = rewritten.trim().replaceAll("^[\"'「【]|[\"'」】]$", "").trim();
        return cleaned.isEmpty() || cleaned.length() > 160 ? question : cleaned;
    }

    public String rewriteQueryWithHistory(String question, List<String> recentHistory) {
        if (question == null || question.isBlank()) {
            return question;
        }
        boolean hasHistory = recentHistory != null && !recentHistory.isEmpty();
        String systemPrompt = hasHistory ? MULTI_TURN_SYSTEM : SINGLE_TURN_SYSTEM;
        String userPayload = hasHistory
                ? "【近期对话历史】：\n" + String.join("\n", recentHistory) + "\n\n【当前用户追问】：\n" + question
                : question;

        String rewritten = chatClient.prompt()
                .system(systemPrompt)
                .user(userPayload)
                .call()
                .content();

        if (rewritten == null || rewritten.isBlank()) {
            return question;
        }
        String cleaned = rewritten.trim().replaceAll("^[\"'「【]|[\"'」】]$", "").trim();
        return cleaned.isEmpty() || cleaned.length() > 260 ? question : cleaned;
    }
}

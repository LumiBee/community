package com.lumibee.hive.rag;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 中文技术领域感知的查询重写器：
 * 1. 多轮场景通过指代词与短追问门控按需触发 LLM 重写，独立完整问句直通检索避免无谓延迟与漂移
 * 2. 使用独立低温度（默认 0.1）与可选专用模型，完整保留专有名词、寄存器地址与报错码
 */
@Component
public class QueryRewriter {

    private static final Pattern COREFERENCE_PATTERN = Pattern.compile(
            "(它|它们|这个|那个|这种|那种|该方案|该方法|上述|上面|刚才|前者|后者|那篇|这段|报错|怎么解决|为什么|然后呢|还有吗|对比一下)");

    private static final String SINGLE_TURN_SYSTEM = """
            你是一个技术知识库检索查询优化助手。请将用户的提问改写为更清晰、适合向量与关键词混合检索的独立检索问句。
            要求：
            1. 保持与原问题相同的语言（中文问题输出中文），不要把中文问题翻译成英文。
            2. 完整保留代码标识、类名、注解名、错误码和英文技术术语（如 Modbus-RTU、0x03、ClassCastException、Redisson）。
            3. 去掉口语寒暄与冗余语气词，不要擅自臆测并添加原问题未提及的具体框架或中间件名称。
            4. 只输出改写后的检索问句本身，不要包含解释、前缀或引号，长度不超过 120 字。
            """;

    private static final String MULTI_TURN_SYSTEM = """
            你是一个多轮技术问答的查询指代消解助手。请结合对话历史，把用户当前最新的追问改写为一个语义完整、不依赖上下文即可独立检索的问句。
            要求：
            1. 把“它、这个、该方法、上面说的、那篇”等指代词替换为对话历史中明确提到的具体技术名词或主题。
            2. 保持与原问题相同的语言（中文问题输出中文），完整保留报错码、寄存器地址、类名与技术术语。
            3. 如果当前问题本身已独立完整，则只需做轻微检索提纯。
            4. 只输出改写后的独立检索问句本身，不要解释、不加前缀，长度不超过 120 字。
            """;

    private static final String SYMPTOM_EXPANSION_SYSTEM = """
            你是一个计算机与物联网系统故障排查检索专家。用户输入了一句偏口语化的故障现象描述，尚未命中专有技术术语。
            请保留原问题的核心动作与对象词汇，同时补充 2~4 个最可能对应的底层技术机理或专业概念关键词。
            要求：
            1. 使用中文输出一行简洁检索词（用空格分隔原问题关键词与扩展术语），总长度不超过 80 字。
            2. 不要输出解释说明、序号或引号。
            """;

    private final ChatClient chatClient;
    private final double rewriteTemperature;
    private final String rewriteModel;

    public QueryRewriter(ChatModel dashScopeChatModel) {
        this(dashScopeChatModel, 0.1, "");
    }

    @Autowired
    public QueryRewriter(
            ChatModel dashScopeChatModel,
            @Value("${rag.rewrite.temperature:0.1}") double rewriteTemperature,
            @Value("${rag.rewrite.model:}") String rewriteModel) {
        this.chatClient = ChatClient.builder(dashScopeChatModel).build();
        this.rewriteTemperature = rewriteTemperature;
        this.rewriteModel = rewriteModel != null ? rewriteModel.trim() : "";
    }

    public boolean needsContextualRewrite(String question, List<String> recentHistory) {
        if (question == null || question.isBlank() || recentHistory == null || recentHistory.isEmpty()) {
            return false;
        }
        String trimmed = question.trim();
        return trimmed.length() <= 16 || COREFERENCE_PATTERN.matcher(trimmed).find();
    }

    public String rewriteQuery(String prompt) {
        return rewriteQueryWithHistory(prompt, List.of());
    }

    public String expandSymptomQuery(String question) {
        if (question == null || question.isBlank()) {
            return question;
        }
        String rewritten = invokeModel(SYMPTOM_EXPANSION_SYSTEM, question);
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
        if (hasHistory && !needsContextualRewrite(question, recentHistory)) {
            return question;
        }
        String systemPrompt = hasHistory ? MULTI_TURN_SYSTEM : SINGLE_TURN_SYSTEM;
        String userPayload = hasHistory
                ? "【近期对话历史】：\n" + String.join("\n", recentHistory) + "\n\n【当前用户追问】：\n" + question
                : question;

        String rewritten = invokeModel(systemPrompt, userPayload);
        if (rewritten == null || rewritten.isBlank()) {
            return question;
        }
        String cleaned = rewritten.trim().replaceAll("^[\"'「【]|[\"'」】]$", "").trim();
        return cleaned.isEmpty() || cleaned.length() > 260 ? question : cleaned;
    }

    private String invokeModel(String systemPrompt, String userPayload) {
        ChatOptions.Builder opts = ChatOptions.builder().temperature(rewriteTemperature);
        if (!rewriteModel.isEmpty()) {
            opts.model(rewriteModel);
        }
        return chatClient.prompt()
                .options(opts.build())
                .system(systemPrompt)
                .user(userPayload)
                .call()
                .content();
    }
}

package com.lumibee.hive.service;

import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.rag.HybridRagRetriever;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.SystemPromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
@Log4j2
public class RagChatService {

    private final ChatClient chatClient;
    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final HybridRagRetriever hybridRagRetriever;

    private static final String SYSTEM_PROMPT = """
            你是一个严谨的专业知识库助手。请严格遵守以下规则：
            1. 只能根据下方带有编号 [1]、[2]... 的【参考上下文】回答用户问题。
            2. 在引用对应观点或数据时，请在句末使用方括号标注出处编号（例如 [1]），便于用户核验。
            3. 如果【参考上下文】为空或不包含足够信息，请直接回答"知识库中未找到相关内容"，严禁自行编造。
            4. 回答条理清晰，善用 Markdown 分点列表或代码块，禁止使用 Markdown 表格。

            【参考上下文】：
            {context}
            """;

    public RagChatService(
            ChatClient.Builder chatClientBuilder,
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever) {
        this.chatClient = chatClientBuilder.build();
        this.vectorStoreProvider = vectorStoreProvider;
        this.hybridRagRetriever = hybridRagRetriever;
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class RagStreamSession {
        private String originalQuery;
        private String rewrittenQuery;
        private String mode;
        private int vectorCandidateCount;
        private int bm25CandidateCount;
        private long retrievalLatencyMs;
        private List<RagCitationDTO> citations;
        private Flux<String> answerStream;
    }

    /**
     * 兼容旧调用签名的流式接口（默认使用 Advanced RAG 模式）。
     */
    public Flux<String> streamAskWithKnowledgeBase(String question, String fileName) {
        return createRagStreamSession(question, null, fileName, "advanced").getAnswerStream();
    }

    public RagStreamSession createRagStreamSession(
            String question, Long userId, String fileName, boolean advancedMode) {
        return createRagStreamSession(question, userId, fileName, advancedMode ? "advanced" : "naive");
    }

    /**
     * 执行指定模式的 RAG 检索（bm25 / naive / hybrid / advanced）并构建带引用溯源的流式会话。
     */
    public RagStreamSession createRagStreamSession(
            String question, Long userId, String fileName, String requestedMode) {

        String mode = (requestedMode == null || requestedMode.isBlank()) ? "advanced" : requestedMode.trim().toLowerCase();
        VectorStore vectorStore;
        try {
            vectorStore = vectorStoreProvider.getIfAvailable();
        } catch (Exception e) {
            log.warn("Elasticsearch 向量库不可用，RAG 问答降级返回提示: {}", e.getMessage());
            return degradedSession(question, mode,
                    "知识库检索服务（Elasticsearch）当前未启动，请先启动 Elasticsearch 后再使用知识库问答。");
        }
        if (vectorStore == null) {
            return degradedSession(question, mode,
                    "知识库检索服务（Elasticsearch）当前未配置或未启动。");
        }

        HybridRagRetriever.RetrievalResult retrieval;
        try {
            retrieval = hybridRagRetriever.retrieve(vectorStore, question, userId, fileName, mode, 5);
        } catch (Exception e) {
            log.warn("Elasticsearch 检索失败: {}", e.getMessage());
            return degradedSession(question, mode,
                    "知识库检索失败（Elasticsearch 连接异常），请检查服务状态后重试。");
        }

        List<Document> docs = retrieval.getDocuments();
        if (docs == null || docs.isEmpty()) {
            return RagStreamSession.builder()
                    .originalQuery(question)
                    .rewrittenQuery(retrieval.getRewrittenQuery())
                    .mode(retrieval.getMode())
                    .vectorCandidateCount(retrieval.getVectorCandidateCount())
                    .bm25CandidateCount(retrieval.getBm25CandidateCount())
                    .retrievalLatencyMs(retrieval.getLatencyMs())
                    .citations(List.of())
                    .answerStream(Flux.just("知识库中未找到与您问题高度相关的内容。您可以尝试切换为「全库检索」，或上传/同步更多相关文档后再提问。"))
                    .build();
        }

        // 组装带引用编号与章节信息的上下文
        List<String> formattedBlocks = new ArrayList<>();
        List<RagCitationDTO> citations = retrieval.getCitations();
        for (int i = 0; i < docs.size(); i++) {
            String sourceLabel = (i < citations.size()) ? citations.get(i).getSourceName() : "文档";
            String sectionTitle = (i < citations.size()) ? citations.get(i).getSectionTitle() : null;
            Integer page = (i < citations.size()) ? citations.get(i).getPageNumber() : null;
            String header;
            if (page != null) {
                header = String.format("[%d] 来源：《%s》（第 %d 页）", i + 1, sourceLabel, page);
            } else if (sectionTitle != null && !sectionTitle.isBlank()) {
                header = String.format("[%d] 来源：《%s》（章节：%s）", i + 1, sourceLabel, sectionTitle);
            } else {
                header = String.format("[%d] 来源：《%s》", i + 1, sourceLabel);
            }
            formattedBlocks.add(header + "\n" + docs.get(i).getText());
        }
        String contextStr = String.join("\n\n---\n\n", formattedBlocks);

        Message systemMessage = new SystemPromptTemplate(SYSTEM_PROMPT)
                .createMessage(Map.of("context", contextStr));
        UserMessage userMessage = new UserMessage(question);
        Prompt prompt = new Prompt(List.of(systemMessage, userMessage));

        Flux<String> answerStream = chatClient.prompt(prompt).stream().content();
        return RagStreamSession.builder()
                .originalQuery(question)
                .rewrittenQuery(retrieval.getRewrittenQuery())
                .mode(retrieval.getMode())
                .vectorCandidateCount(retrieval.getVectorCandidateCount())
                .bm25CandidateCount(retrieval.getBm25CandidateCount())
                .retrievalLatencyMs(retrieval.getLatencyMs())
                .citations(citations)
                .answerStream(answerStream)
                .build();
    }

    private RagStreamSession degradedSession(String question, String mode, String message) {
        return RagStreamSession.builder()
                .originalQuery(question)
                .rewrittenQuery(question)
                .mode(mode)
                .citations(List.of())
                .answerStream(Flux.just(message))
                .build();
    }
}

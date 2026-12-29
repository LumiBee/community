package com.lumibee.hive.service;

import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.rag.HybridRagRetriever;
import com.lumibee.hive.rag.MarkdownSectionSplitter;
import com.lumibee.hive.rag.QueryRouter;
import com.lumibee.hive.rag.RagObservabilityService;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.SystemPromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@Log4j2
public class RagChatService {

    private static final int MAX_SESSIONS = 400;
    private static final int MAX_TURNS_PER_SESSION = 4;

    private final ChatClient chatClient;
    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final HybridRagRetriever hybridRagRetriever;
    private final ObjectProvider<RagConversationService> conversationServiceProvider;
    private final ObjectProvider<ArticleMapper> articleMapperProvider;
    private final ObjectProvider<MarkdownSectionSplitter> markdownSplitterProvider;
    private final ObjectProvider<RagObservabilityService> observabilityServiceProvider;

    private final Map<String, Deque<RagConversationService.ChatTurn>> fallbackStore = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Deque<RagConversationService.ChatTurn>> eldest) {
                    return size() > MAX_SESSIONS;
                }
            });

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
        this(chatClientBuilder, vectorStoreProvider, hybridRagRetriever, null, null, null);
    }

    public RagChatService(
            ChatClient.Builder chatClientBuilder,
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectProvider<RagConversationService> conversationServiceProvider) {
        this(chatClientBuilder, vectorStoreProvider, hybridRagRetriever, conversationServiceProvider, null, null);
    }

    @Autowired
    public RagChatService(
            ChatClient.Builder chatClientBuilder,
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectProvider<RagConversationService> conversationServiceProvider,
            ObjectProvider<ArticleMapper> articleMapperProvider,
            ObjectProvider<MarkdownSectionSplitter> markdownSplitterProvider,
            ObjectProvider<RagObservabilityService> observabilityServiceProvider) {
        this.chatClient = chatClientBuilder.build();
        this.vectorStoreProvider = vectorStoreProvider;
        this.hybridRagRetriever = hybridRagRetriever;
        this.conversationServiceProvider = conversationServiceProvider;
        this.articleMapperProvider = articleMapperProvider;
        this.markdownSplitterProvider = markdownSplitterProvider;
        this.observabilityServiceProvider = observabilityServiceProvider;
    }

    public RagChatService(
            ChatClient.Builder chatClientBuilder,
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever,
            ObjectProvider<RagConversationService> conversationServiceProvider,
            ObjectProvider<ArticleMapper> articleMapperProvider,
            ObjectProvider<MarkdownSectionSplitter> markdownSplitterProvider) {
        this(chatClientBuilder, vectorStoreProvider, hybridRagRetriever,
                conversationServiceProvider, articleMapperProvider, markdownSplitterProvider, null);
    }

    @Data
    @Builder
    @AllArgsConstructor
    public static class RagStreamSession {
        private String originalQuery;
        private String rewrittenQuery;
        private String mode;
        private String routeType;
        private int vectorCandidateCount;
        private int bm25CandidateCount;
        private int parentExpandedCount;
        private boolean cacheHit;
        private boolean rerankApplied;
        private long retrievalLatencyMs;
        private List<RagCitationDTO> citations;
        private Flux<String> answerStream;
    }

    public Flux<String> streamAskWithKnowledgeBase(String question, String fileName) {
        return createRagStreamSession(question, null, fileName, "advanced", null).getAnswerStream();
    }

    public RagStreamSession createRagStreamSession(
            String question, Long userId, String fileName, boolean advancedMode) {
        return createRagStreamSession(question, userId, fileName, advancedMode ? "advanced" : "naive", null);
    }

    public RagStreamSession createRagStreamSession(
            String question, Long userId, String fileName, String requestedMode) {
        return createRagStreamSession(question, userId, fileName, requestedMode, null);
    }

    public RagStreamSession createRagStreamSession(
            String question, Long userId, String fileName, String requestedMode, String conversationId) {
        return createRagStreamSession(question, userId, fileName, requestedMode, conversationId, null);
    }

    public RagStreamSession createRagStreamSession(
            String question,
            Long userId,
            String fileName,
            String requestedMode,
            String conversationId,
            Integer articleId) {
        return createRagStreamSession(question, userId, fileName, requestedMode, conversationId, articleId, false);
    }

    /**
     * 执行多轮上下文感知的 RAG 检索（bm25 / naive / hybrid / rerank / advanced），
     * 支持按 articleId 直接进入站内文章伴读模式或按 includeCommunity 联合检索个人私有库与社区公开文章。
     */
    public RagStreamSession createRagStreamSession(
            String question,
            Long userId,
            String fileName,
            String requestedMode,
            String conversationId,
            Integer articleId,
            boolean includeCommunity) {

        String mode = (requestedMode == null || requestedMode.isBlank()) ? "advanced" : requestedMode.trim().toLowerCase();
        String sessionKey = buildSessionKey(userId, conversationId);
        List<RagConversationService.ChatTurn> recentTurns = snapshotTurns(sessionKey);
        List<String> historyStrings = recentTurns.stream()
                .map(t -> "用户: " + t.getUserQuestion() + "\n助手: " + summarizeTurnAnswer(t.getAssistantAnswer()))
                .toList();

        HybridRagRetriever.RetrievalResult retrieval = null;
        if (articleId != null) {
            retrieval = retrieveArticleCompanion(question, userId, articleId, mode, historyStrings);
            if (retrieval == null) {
                return degradedSession(question, mode, "未找到该文章或您无权访问该文章内容。");
            }
        }

        if (retrieval == null) {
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

            try {
                retrieval = hybridRagRetriever.retrieve(
                        vectorStore, question, userId, fileName, mode, historyStrings, 5, false, includeCommunity);
            } catch (Exception e) {
                log.warn("Elasticsearch 检索失败: {}", e.getMessage());
                return degradedSession(question, mode,
                        "知识库检索失败（Elasticsearch 连接异常），请检查服务状态后重试。");
            }
        }

        List<Document> docs = retrieval.getDocuments();
        if (docs == null || docs.isEmpty()) {
            return RagStreamSession.builder()
                    .originalQuery(question)
                    .rewrittenQuery(retrieval.getRewrittenQuery())
                    .mode(retrieval.getMode())
                    .routeType(retrieval.getRouteType())
                    .vectorCandidateCount(retrieval.getVectorCandidateCount())
                    .bm25CandidateCount(retrieval.getBm25CandidateCount())
                    .parentExpandedCount(retrieval.getParentExpandedCount())
                    .cacheHit(retrieval.isCacheHit())
                    .rerankApplied(retrieval.isRerankApplied())
                    .retrievalLatencyMs(retrieval.getLatencyMs())
                    .citations(List.of())
                    .answerStream(Flux.just("知识库中未找到与您问题高度相关的内容。您可以尝试切换为「全库检索」，或上传/同步更多相关文档后再提问。"))
                    .build();
        }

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

        List<Message> promptMessages = new ArrayList<>();
        promptMessages.add(new SystemPromptTemplate(SYSTEM_PROMPT).createMessage(Map.of("context", contextStr)));
        for (RagConversationService.ChatTurn turn : recentTurns) {
            promptMessages.add(new UserMessage(turn.getUserQuestion()));
            promptMessages.add(new AssistantMessage(summarizeTurnAnswer(turn.getAssistantAnswer())));
        }
        promptMessages.add(new UserMessage(question));

        final String finalRewrittenQuery = retrieval.getRewrittenQuery();
        final String finalMode = retrieval.getMode();
        final long genStartNanos = System.nanoTime();
        final AtomicBoolean firstTokenRecorded = new AtomicBoolean(false);
        StringBuilder answerBuffer = new StringBuilder();
        Flux<String> answerStream = chatClient.prompt(new Prompt(promptMessages)).stream().content()
                .doOnNext(chunk -> {
                    if (chunk != null && !chunk.isEmpty() && firstTokenRecorded.compareAndSet(false, true)) {
                        RagObservabilityService obs = observabilityServiceProvider != null
                                ? observabilityServiceProvider.getIfAvailable()
                                : null;
                        if (obs != null) {
                            obs.recordGenerationTtft((System.nanoTime() - genStartNanos) / 1_000_000L, finalMode);
                        }
                    }
                    answerBuffer.append(chunk);
                })
                .doOnComplete(() -> {
                    RagObservabilityService obs = observabilityServiceProvider != null
                            ? observabilityServiceProvider.getIfAvailable()
                            : null;
                    if (obs != null) {
                        obs.recordGenerationDuration((System.nanoTime() - genStartNanos) / 1_000_000L, finalMode);
                    }
                    if (sessionKey != null && !answerBuffer.isEmpty()) {
                        appendTurn(userId, conversationId, question, answerBuffer.toString(),
                                finalRewrittenQuery, citations);
                    }
                });

        return RagStreamSession.builder()
                .originalQuery(question)
                .rewrittenQuery(retrieval.getRewrittenQuery())
                .mode(retrieval.getMode())
                .routeType(retrieval.getRouteType())
                .vectorCandidateCount(retrieval.getVectorCandidateCount())
                .bm25CandidateCount(retrieval.getBm25CandidateCount())
                .parentExpandedCount(retrieval.getParentExpandedCount())
                .cacheHit(retrieval.isCacheHit())
                .rerankApplied(retrieval.isRerankApplied())
                .retrievalLatencyMs(retrieval.getLatencyMs())
                .citations(citations)
                .answerStream(answerStream)
                .build();
    }

    public String generateSingleTurnAnswer(String question, List<Document> docs, List<RagCitationDTO> citations) {
        if (docs == null || docs.isEmpty()) {
            return "知识库中未找到相关内容。";
        }
        List<String> formattedBlocks = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            String sourceLabel = (citations != null && i < citations.size()) ? citations.get(i).getSourceName() : "文档";
            formattedBlocks.add(String.format("[%d] 来源：《%s》\n%s", i + 1, sourceLabel, docs.get(i).getText()));
        }
        String contextStr = String.join("\n\n---\n\n", formattedBlocks);
        Message systemMessage = new SystemPromptTemplate(SYSTEM_PROMPT).createMessage(Map.of("context", contextStr));
        return chatClient.prompt(new Prompt(List.of(systemMessage, new UserMessage(question)))).call().content();
    }

    private String buildSessionKey(Long userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        return (userId != null ? userId : "anon") + ":" + conversationId.trim();
    }

    private List<RagConversationService.ChatTurn> snapshotTurns(String sessionKey) {
        if (sessionKey == null) {
            return List.of();
        }
        RagConversationService convService = conversationServiceProvider != null
                ? conversationServiceProvider.getIfAvailable()
                : null;
        if (convService != null) {
            return convService.getRecentTurns(sessionKey, MAX_TURNS_PER_SESSION);
        }
        synchronized (fallbackStore) {
            Deque<RagConversationService.ChatTurn> deque = fallbackStore.get(sessionKey);
            return deque == null ? List.of() : new ArrayList<>(deque);
        }
    }

    private void appendTurn(
            Long userId,
            String conversationId,
            String question,
            String answer,
            String rewrittenQuery,
            List<RagCitationDTO> citations) {
        RagConversationService convService = conversationServiceProvider != null
                ? conversationServiceProvider.getIfAvailable()
                : null;
        if (convService != null) {
            convService.appendTurn(userId, conversationId, "rag", question, answer, rewrittenQuery, citations);
            return;
        }
        String sessionKey = buildSessionKey(userId, conversationId);
        if (sessionKey == null) {
            return;
        }
        synchronized (fallbackStore) {
            Deque<RagConversationService.ChatTurn> deque = fallbackStore.computeIfAbsent(sessionKey, k -> new ArrayDeque<>());
            deque.addLast(new RagConversationService.ChatTurn(question, answer));
            while (deque.size() > MAX_TURNS_PER_SESSION) {
                deque.removeFirst();
            }
        }
    }

    private String summarizeTurnAnswer(String answer) {
        if (answer == null) {
            return "";
        }
        String cleaned = answer.replaceAll("\\s+", " ").trim();
        return cleaned.length() > 360 ? cleaned.substring(0, 360) + "..." : cleaned;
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

    private HybridRagRetriever.RetrievalResult retrieveArticleCompanion(
            String question,
            Long userId,
            Integer articleId,
            String mode,
            List<String> historyStrings) {
        long startNanos = System.nanoTime();
        ArticleMapper mapper = articleMapperProvider != null ? articleMapperProvider.getIfAvailable() : null;
        if (mapper == null) {
            return null;
        }
        Article article = mapper.selectById(articleId);
        if (article == null || (article.getDeleted() != null && article.getDeleted() != 0)) {
            return null;
        }
        if (article.getStatus() != Article.ArticleStatus.published && !Objects.equals(article.getUserId(), userId)) {
            return null;
        }
        if (article.getContent() == null || article.getContent().isBlank()) {
            return null;
        }

        String title = (article.getTitle() != null && !article.getTitle().isBlank())
                ? article.getTitle().trim()
                : "文章 #" + articleId;

        VectorStore vectorStore = null;
        try {
            vectorStore = vectorStoreProvider != null ? vectorStoreProvider.getIfAvailable() : null;
        } catch (Exception ignored) {
            // fallback to in-memory article splitting
        }
        if (vectorStore != null && Objects.equals(article.getUserId(), userId)) {
            try {
                HybridRagRetriever.RetrievalResult esResult = hybridRagRetriever.retrieve(
                        vectorStore, question, userId, title, mode, historyStrings, 5);
                if (esResult != null && esResult.getDocuments() != null && !esResult.getDocuments().isEmpty()) {
                    return esResult;
                }
            } catch (Exception ignored) {
                // fallback to direct article content
            }
        }

        MarkdownSectionSplitter splitter = markdownSplitterProvider != null
                ? markdownSplitterProvider.getIfAvailable()
                : null;
        if (splitter == null) {
            splitter = new MarkdownSectionSplitter();
        }

        String fullText = "# " + title + "\n\n" + article.getContent();
        List<Document> sections = splitter.split(title, fullText, Map.of(
                "source_filename", title,
                "doc_type", "article",
                "article_id", articleId));
        if (sections.isEmpty()) {
            return null;
        }

        QueryRouter.RouteType routeType = new QueryRouter().route(question, title, historyStrings);
        List<Document> selected;
        if (routeType == QueryRouter.RouteType.GLOBAL_SUMMARY || sections.size() <= 5) {
            selected = sections.stream().limit(6).toList();
        } else {
            Set<String> queryTerms = hybridRagRetriever.extractTerms(question);
            List<Document> ranked = new ArrayList<>(sections);
            ranked.sort(Comparator.comparingDouble(
                    (Document d) -> hybridRagRetriever.computeLexicalScore(d.getText(), queryTerms)).reversed());
            selected = ranked.stream().limit(5).toList();
        }

        List<RagCitationDTO> citations = new ArrayList<>(selected.size());
        for (int i = 0; i < selected.size(); i++) {
            Document doc = selected.get(i);
            String sectionTitle = doc.getMetadata().get("section_title") != null
                    ? String.valueOf(doc.getMetadata().get("section_title"))
                    : null;
            String rawText = doc.getText() != null ? doc.getText().replaceAll("\\s+", " ").trim() : "";
            String snippet = rawText.length() > 180 ? rawText.substring(0, 180) + "..." : rawText;
            citations.add(RagCitationDTO.builder()
                    .index(i + 1)
                    .sourceName(title)
                    .docType("article")
                    .sectionTitle(sectionTitle)
                    .articleId(articleId)
                    .score(1.0)
                    .snippet(snippet)
                    .build());
        }

        long latencyMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        return HybridRagRetriever.RetrievalResult.builder()
                .originalQuery(question)
                .rewrittenQuery(question)
                .mode(mode)
                .routeType("ARTICLE_COMPANION")
                .vectorCandidateCount(0)
                .bm25CandidateCount(sections.size())
                .parentExpandedCount(0)
                .cacheHit(false)
                .rerankApplied(false)
                .latencyMs(latencyMs)
                .documents(selected)
                .citations(citations)
                .build();
    }
}

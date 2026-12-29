package com.lumibee.hive.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.KnowledgeDocumentDTO;
import com.lumibee.hive.model.User;
import com.lumibee.hive.rag.KnowledgeGraphService;
import com.lumibee.hive.rag.RagObservabilityService;
import com.lumibee.hive.service.KnowledgeBaseService;
import com.lumibee.hive.service.RagChatService;
import com.lumibee.hive.service.RagConversationService;
import com.lumibee.hive.service.RagEvaluationService;
import com.lumibee.hive.service.UserService;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.Disposable;

@RestController
@RequestMapping("/ai/rag")
@Log4j2
public class RagController {

    private static final ExecutorService STREAM_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final KnowledgeBaseService knowledgeBaseService;
    private final RagChatService ragChatService;
    private final RagEvaluationService ragEvaluationService;
    private final UserService userService;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<RagConversationService> ragConversationServiceProvider;
    private final ObjectProvider<KnowledgeGraphService> knowledgeGraphServiceProvider;
    private final ObjectProvider<RagObservabilityService> observabilityServiceProvider;

    public RagController(
            KnowledgeBaseService knowledgeBaseService,
            RagChatService ragChatService,
            RagEvaluationService ragEvaluationService,
            UserService userService,
            ObjectMapper objectMapper) {
        this(knowledgeBaseService, ragChatService, ragEvaluationService, userService, objectMapper, null, null, null);
    }

    public RagController(
            KnowledgeBaseService knowledgeBaseService,
            RagChatService ragChatService,
            RagEvaluationService ragEvaluationService,
            UserService userService,
            ObjectMapper objectMapper,
            ObjectProvider<RagConversationService> ragConversationServiceProvider) {
        this(knowledgeBaseService, ragChatService, ragEvaluationService, userService, objectMapper,
                ragConversationServiceProvider, null, null);
    }

    @Autowired
    public RagController(
            KnowledgeBaseService knowledgeBaseService,
            RagChatService ragChatService,
            RagEvaluationService ragEvaluationService,
            UserService userService,
            ObjectMapper objectMapper,
            ObjectProvider<RagConversationService> ragConversationServiceProvider,
            ObjectProvider<KnowledgeGraphService> knowledgeGraphServiceProvider,
            ObjectProvider<RagObservabilityService> observabilityServiceProvider) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.ragChatService = ragChatService;
        this.ragEvaluationService = ragEvaluationService;
        this.userService = userService;
        this.objectMapper = objectMapper;
        this.ragConversationServiceProvider = ragConversationServiceProvider;
        this.knowledgeGraphServiceProvider = knowledgeGraphServiceProvider;
        this.observabilityServiceProvider = observabilityServiceProvider;
    }

    /**
     * 上传文档构建个人知识库（支持 PDF / Markdown / TXT，支持用户隔离与同名去重覆盖）
     */
    @PostMapping("/upload")
    public ResponseEntity<?> uploadDocument(
            @RequestParam("file") MultipartFile file,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "上传文件不能为空"));
        }
        String originalFilename = StringUtils.cleanPath(
                file.getOriginalFilename() != null ? file.getOriginalFilename() : "");
        String lowerName = originalFilename.toLowerCase();
        boolean isPdf = lowerName.endsWith(".pdf");
        boolean isDocx = lowerName.endsWith(".docx");
        boolean isMarkdown = lowerName.endsWith(".md") || lowerName.endsWith(".markdown") || lowerName.endsWith(".txt");
        if (!isPdf && !isDocx && !isMarkdown) {
            return ResponseEntity.badRequest().body(Map.of("message", "仅支持上传 PDF、Word (.docx)、Markdown (.md) 或文本 (.txt) 文档"));
        }

        if (isPdf) {
            try (InputStream is = file.getInputStream()) {
                byte[] header = new byte[5];
                if (is.read(header) < 5 || !"%PDF-".equals(new String(header, StandardCharsets.US_ASCII))) {
                    return ResponseEntity.badRequest().body(Map.of("message", "无效的 PDF 文件内容"));
                }
            } catch (Exception e) {
                return ResponseEntity.badRequest().body(Map.of("message", "无法读取上传文件"));
            }
        }

        try {
            KnowledgeDocumentDTO doc;
            if (isPdf) {
                doc = knowledgeBaseService.processAndStorePdf(file, currentUser.getId());
            } else if (isDocx) {
                doc = knowledgeBaseService.processAndStoreDocx(file, currentUser.getId());
            } else {
                doc = knowledgeBaseService.processAndStoreMarkdown(file, currentUser.getId());
            }
            return ResponseEntity.ok(Map.of(
                    "message", "文档【" + originalFilename + "】处理并向量化成功！",
                    "document", doc));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", e.getMessage()));
        } catch (Exception e) {
            log.error("RAG 文档处理失败: {}", originalFilename, e);
            return ResponseEntity.internalServerError().body(Map.of("message", "文档处理失败，请稍后重试"));
        }
    }

    /**
     * 一键导入内置物联网研发基准语料至当前用户 RAG 知识库
     */
    @PostMapping("/seed-iot-corpus")
    public ResponseEntity<?> seedBuiltInIotCorpus(@AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        try {
            return ResponseEntity.ok(knowledgeBaseService.seedBuiltInIotCorpus(currentUser.getId()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", e.getMessage()));
        } catch (Exception e) {
            log.error("导入物联网基准语料失败: userId={}", currentUser.getId(), e);
            return ResponseEntity.internalServerError().body(Map.of("message", "导入物联网基准语料失败，请稍后重试"));
        }
    }

    /**
     * 一键同步当前用户已发布的站内文章到个人 RAG 知识库
     */
    @PostMapping("/sync-articles")
    public ResponseEntity<?> syncPublishedArticles(@AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        try {
            Map<String, Object> summary = knowledgeBaseService.syncUserPublishedArticles(currentUser.getId());
            return ResponseEntity.ok(summary);
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", e.getMessage()));
        } catch (Exception e) {
            log.error("同步站内文章到知识库失败: userId={}", currentUser.getId(), e);
            return ResponseEntity.internalServerError().body(Map.of("message", "同步站内文章失败，请稍后重试"));
        }
    }

    /**
     * 查询当前用户的知识库文档列表（含 PDF 与同步的站内文章）
     */
    @GetMapping("/documents")
    public ResponseEntity<?> listDocuments(@AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        List<KnowledgeDocumentDTO> docs = knowledgeBaseService.listUserDocuments(currentUser.getId());
        return ResponseEntity.ok(docs);
    }

    /**
     * 删除当前用户的某篇知识库文档及其向量切片
     */
    @DeleteMapping("/documents/{id}")
    public ResponseEntity<?> deleteDocument(
            @PathVariable Long id,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        try {
            boolean deleted = knowledgeBaseService.deleteDocument(id, currentUser.getId());
            return deleted
                    ? ResponseEntity.ok(Map.of("deleted", true))
                    : ResponseEntity.notFound().build();
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", e.getMessage()));
        }
    }

    /**
     * 知识库流式问答接口 (SSE)
     * 采用虚拟线程异步执行检索与重排，不阻塞 Servlet 工作线程，并将流生命周期与客户端断开事件绑定及时回收资源。
     */
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(
            @RequestParam("question") String question,
            @RequestParam(value = "fileName", required = false) String fileName,
            @RequestParam(value = "mode", defaultValue = "advanced") String mode,
            @RequestParam(value = "conversationId", required = false) String conversationId,
            @RequestParam(value = "articleId", required = false) Integer articleId,
            @RequestParam(value = "includeCommunity", defaultValue = "false") boolean includeCommunity,
            @AuthenticationPrincipal Principal principal,
            HttpServletResponse response) {

        if (response != null) {
            response.setHeader("X-Accel-Buffering", "no");
            response.setHeader("Cache-Control", "no-cache");
        }
        SseEmitter emitter = new SseEmitter(300_000L);
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        Long userId = currentUser != null ? currentUser.getId() : null;

        AtomicBoolean terminated = new AtomicBoolean(false);
        AtomicReference<Disposable> subscriptionRef = new AtomicReference<>();
        AtomicReference<CompletableFuture<Void>> futureRef = new AtomicReference<>();

        Runnable cleanup = () -> {
            terminated.set(true);
            Disposable sub = subscriptionRef.getAndSet(null);
            if (sub != null && !sub.isDisposed()) {
                sub.dispose();
            }
            CompletableFuture<Void> future = futureRef.getAndSet(null);
            if (future != null && !future.isDone()) {
                future.cancel(true);
            }
        };

        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            safeComplete(emitter);
        });
        emitter.onError(ex -> cleanup.run());

        CompletableFuture<Void> task = CompletableFuture.runAsync(() -> {
            if (terminated.get()) {
                return;
            }
            safeSendEvent(emitter, "status", Map.of("stage", "retrieving", "message", "正在检索知识库并重排上下文..."), terminated, cleanup);

            RagChatService.RagStreamSession session = ragChatService.createRagStreamSession(
                    question, userId, fileName, mode, conversationId, articleId, includeCommunity);

            if (terminated.get()) {
                return;
            }

            Map<String, Object> metaPayload = new LinkedHashMap<>();
            metaPayload.put("mode", session.getMode());
            metaPayload.put("routeType", session.getRouteType() != null ? session.getRouteType() : "DIRECT");
            metaPayload.put("rewrittenQuery", session.getRewrittenQuery() != null ? session.getRewrittenQuery() : question);
            metaPayload.put("hitCount", session.getCitations() != null ? session.getCitations().size() : 0);
            metaPayload.put("vectorCandidates", session.getVectorCandidateCount());
            metaPayload.put("bm25Candidates", session.getBm25CandidateCount());
            metaPayload.put("parentExpandedCount", session.getParentExpandedCount());
            metaPayload.put("cacheHit", session.isCacheHit());
            metaPayload.put("rerankApplied", session.isRerankApplied());
            metaPayload.put("latencyMs", session.getRetrievalLatencyMs());
            if (!safeSendEvent(emitter, "meta", metaPayload, terminated, cleanup)) {
                return;
            }

            if (session.getCitations() != null && !session.getCitations().isEmpty()) {
                if (!safeSendEvent(emitter, "citations", session.getCitations(), terminated, cleanup)) {
                    return;
                }
            }

            if (terminated.get()) {
                return;
            }

            Disposable disposable = session.getAnswerStream()
                    .subscribe(
                            content -> {
                                if (terminated.get() || content == null) {
                                    return;
                                }
                                if (!safeSendEvent(emitter, "delta", Map.of("text", content), terminated, cleanup)) {
                                    log.debug("客户端已断开 RAG SSE 连接，终止模型流");
                                }
                            },
                            err -> {
                                if (terminated.compareAndSet(false, true)) {
                                    try {
                                        emitter.send(SseEmitter.event()
                                                .name("error")
                                                .data(objectMapper.writeValueAsString(Map.of(
                                                        "code", "RAG_STREAM_ERROR",
                                                        "message", err.getMessage() != null ? err.getMessage() : "流式问答异常"))));
                                    } catch (Exception ignored) {
                                        // emitter already completed
                                    }
                                    safeComplete(emitter);
                                }
                                cleanup.run();
                            },
                            () -> {
                                if (terminated.compareAndSet(false, true)) {
                                    safeComplete(emitter);
                                }
                                cleanup.run();
                            });

            subscriptionRef.set(disposable);
            if (terminated.get() && !disposable.isDisposed()) {
                disposable.dispose();
            }
        }, STREAM_EXECUTOR);

        futureRef.set(task);
        task.whenComplete((ignored, ex) -> {
            if (ex != null && !(ex instanceof java.util.concurrent.CancellationException)) {
                log.error("RAG SSE 异步处理异常", ex);
                if (terminated.compareAndSet(false, true)) {
                    try {
                        emitter.completeWithError(ex);
                    } catch (Exception ignored2) {
                        // ignore
                    }
                }
                cleanup.run();
            }
        });

        return emitter;
    }

    /**
     * 获取当前用户的 RAG 历史会话列表
     */
    @GetMapping("/conversations")
    public ResponseEntity<?> listConversations(
            @RequestParam(value = "assistantType", defaultValue = "rag") String assistantType,
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        RagConversationService convService = ragConversationServiceProvider != null
                ? ragConversationServiceProvider.getIfAvailable()
                : null;
        if (convService == null) {
            return ResponseEntity.ok(List.of());
        }
        int safeLimit = Math.max(1, Math.min(50, limit));
        return ResponseEntity.ok(convService.listUserConversations(currentUser.getId(), assistantType, safeLimit));
    }

    /**
     * 获取指定 RAG 会话的历史消息明细（含引用溯源）
     */
    @GetMapping("/conversations/{conversationId}/messages")
    public ResponseEntity<?> getConversationMessages(
            @PathVariable String conversationId,
            @RequestParam(value = "assistantType", required = false) String assistantType,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        RagConversationService convService = ragConversationServiceProvider != null
                ? ragConversationServiceProvider.getIfAvailable()
                : null;
        if (convService == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(convService.getConversationMessages(currentUser.getId(), conversationId, assistantType));
    }

    /**
     * 删除指定 RAG 历史会话
     */
    @DeleteMapping("/conversations/{conversationId}")
    public ResponseEntity<?> deleteConversation(
            @PathVariable String conversationId,
            @RequestParam(value = "assistantType", required = false) String assistantType,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        RagConversationService convService = ragConversationServiceProvider != null
                ? ragConversationServiceProvider.getIfAvailable()
                : null;
        if (convService == null) {
            return ResponseEntity.ok(Map.of("deleted", false));
        }
        boolean deleted = convService.deleteConversation(currentUser.getId(), conversationId, assistantType);
        return ResponseEntity.ok(Map.of("deleted", deleted));
    }

    private boolean safeSendEvent(
            SseEmitter emitter,
            String eventName,
            Object payload,
            AtomicBoolean terminated,
            Runnable cleanup) {
        if (terminated.get()) {
            return false;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name(eventName)
                    .data(objectMapper.writeValueAsString(payload)));
            return true;
        } catch (Exception e) {
            log.debug("发送 SSE {} 事件失败（客户端可能已断开）: {}", eventName, e.getMessage());
            cleanup.run();
            safeComplete(emitter);
            return false;
        }
    }

    private void safeComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // already completed
        }
    }

    /**
     * 基于存量父级切片重建当前用户的实体关系图谱
     */
    @PostMapping("/graph/rebuild")
    public ResponseEntity<?> rebuildKnowledgeGraph(@AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        KnowledgeGraphService graphService = knowledgeGraphServiceProvider != null
                ? knowledgeGraphServiceProvider.getIfAvailable()
                : null;
        if (graphService == null) {
            return ResponseEntity.ok(Map.of("documentsReindexed", 0, "totalEdges", 0));
        }
        return ResponseEntity.ok(graphService.rebuildUserGraphFromParentChunks(currentUser.getId()));
    }

    /**
     * 查询当前用户个人知识库的轻量实体关系图谱摘要
     */
    @GetMapping("/graph")
    public ResponseEntity<?> getKnowledgeGraph(
            @RequestParam(value = "limit", defaultValue = "60") int limit,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        KnowledgeGraphService graphService = knowledgeGraphServiceProvider != null
                ? knowledgeGraphServiceProvider.getIfAvailable()
                : null;
        if (graphService == null) {
            return ResponseEntity.ok(Map.of("nodes", List.of(), "edges", List.of(), "edgeCount", 0));
        }
        return ResponseEntity.ok(graphService.getUserGraphSummary(currentUser.getId(), limit));
    }

    /**
     * 获取 RAG 运行时 LLMOps 观测指标摘要
     */
    @GetMapping("/metrics")
    public ResponseEntity<?> getRagMetrics(@AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        RagObservabilityService obs = observabilityServiceProvider != null
                ? observabilityServiceProvider.getIfAvailable()
                : null;
        if (obs == null) {
            return ResponseEntity.ok(Map.of());
        }
        return ResponseEntity.ok(obs.getMetricsSummary());
    }

    /**
     * 提交 RAG 回答满意度反馈（up / down）
     */
    @PostMapping("/feedback")
    public ResponseEntity<?> submitFeedback(
            @RequestBody Map<String, Object> body,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        RagObservabilityService obs = observabilityServiceProvider != null
                ? observabilityServiceProvider.getIfAvailable()
                : null;
        if (obs == null || body == null) {
            return ResponseEntity.ok(Map.of("recorded", false));
        }
        String conversationId = body.get("conversationId") != null ? String.valueOf(body.get("conversationId")) : null;
        Integer messageIndex = body.get("messageIndex") instanceof Number n ? n.intValue() : null;
        String rating = body.get("rating") != null ? String.valueOf(body.get("rating")) : "";
        String comment = body.get("comment") != null ? String.valueOf(body.get("comment")) : null;
        String queryText = body.get("query") != null ? String.valueOf(body.get("query")) : null;
        String answerExcerpt = body.get("answer") != null ? String.valueOf(body.get("answer")) : null;
        String citationsJson = null;
        if (body.get("citations") != null) {
            try {
                citationsJson = objectMapper.writeValueAsString(body.get("citations"));
            } catch (Exception ignored) {
                // optional snapshot
            }
        }
        try {
            obs.recordFeedback(currentUser.getId(), conversationId, messageIndex, rating, comment,
                    queryText, answerExcerpt, citationsJson);
            return ResponseEntity.ok(Map.of("recorded", true, "rating", rating));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    /**
     * 查询当前用户的近期 RAG 点踩 Bad Case 记录
     */
    @GetMapping("/feedback/bad-cases")
    public ResponseEntity<?> getRecentBadCases(
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        RagObservabilityService obs = observabilityServiceProvider != null
                ? observabilityServiceProvider.getIfAvailable()
                : null;
        if (obs == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(obs.getRecentBadCases(currentUser.getId(), limit));
    }

    /**
     * RAG 多策略消融实验评测接口（同步，对比 bm25 / naive / hybrid / rerank / advanced 检索指标）
     */
    @PostMapping("/evaluate")
    public ResponseEntity<?> evaluateRetrieval(
            @RequestBody(required = false) Map<String, Object> body,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        ParsedEvalRequest req = parseEvalRequest(body);
        try {
            return ResponseEntity.ok(ragEvaluationService.evaluate(
                    currentUser.getId(), req.modes(), req.customCases(), req.topK(),
                    req.includeGenerationEval(), req.generationSampleLimit()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", e.getMessage()));
        }
    }

    /**
     * 异步发起 RAG 消融与原子声明级忠实度评测任务（避免前端超时）
     */
    @PostMapping("/evaluate/async")
    public ResponseEntity<?> startAsyncEvaluation(
            @RequestBody(required = false) Map<String, Object> body,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        ParsedEvalRequest req = parseEvalRequest(body);
        try {
            RagEvaluationService.EvalJobStatus job = ragEvaluationService.startAsyncEvaluation(
                    currentUser.getId(), req.modes(), req.customCases(), req.topK(),
                    req.includeGenerationEval(), req.generationSampleLimit());
            return ResponseEntity.accepted().body(Map.of(
                    "jobId", job.getJobId(),
                    "status", job.getStatus(),
                    "completedModes", job.getCompletedModes(),
                    "totalModes", job.getTotalModes(),
                    "currentMode", job.getCurrentMode()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", e.getMessage()));
        }
    }

    /**
     * 查询异步评测任务进度与最终报告
     */
    @GetMapping("/evaluate/jobs/{jobId}")
    public ResponseEntity<?> getEvaluationJob(
            @PathVariable String jobId,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        try {
            RagEvaluationService.EvalJobStatus job = ragEvaluationService.getEvaluationJob(jobId, currentUser.getId());
            return job != null ? ResponseEntity.ok(job) : ResponseEntity.notFound().build();
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", e.getMessage()));
        }
    }

    private ParsedEvalRequest parseEvalRequest(Map<String, Object> body) {
        int topK = 5;
        boolean includeGenerationEval = false;
        int generationSampleLimit = 6;
        List<String> modes = null;
        List<RagEvaluationService.EvalCase> customCases = null;
        if (body != null) {
            if (body.get("topK") instanceof Number n) {
                topK = Math.max(1, Math.min(20, n.intValue()));
            }
            if (body.get("includeGenerationEval") instanceof Boolean b) {
                includeGenerationEval = b;
            }
            if (body.get("generationSampleLimit") instanceof Number n) {
                generationSampleLimit = Math.max(1, Math.min(100, n.intValue()));
            }
            if (body.get("modes") instanceof List<?> rawModes) {
                modes = rawModes.stream().map(String::valueOf).toList();
            }
            if (body.get("cases") instanceof List<?> rawCases) {
                customCases = objectMapper.convertValue(
                        rawCases,
                        objectMapper.getTypeFactory().constructCollectionType(
                                List.class, RagEvaluationService.EvalCase.class));
            }
        }
        return new ParsedEvalRequest(topK, includeGenerationEval, generationSampleLimit, modes, customCases);
    }

    private record ParsedEvalRequest(
            int topK,
            boolean includeGenerationEval,
            int generationSampleLimit,
            List<String> modes,
            List<RagEvaluationService.EvalCase> customCases) {
    }
}

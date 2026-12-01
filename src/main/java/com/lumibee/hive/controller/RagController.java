package com.lumibee.hive.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.KnowledgeDocumentDTO;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.KnowledgeBaseService;
import com.lumibee.hive.service.RagChatService;
import com.lumibee.hive.service.RagEvaluationService;
import com.lumibee.hive.service.UserService;
import lombok.extern.log4j.Log4j2;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/ai/rag")
@Log4j2
public class RagController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final RagChatService ragChatService;
    private final RagEvaluationService ragEvaluationService;
    private final UserService userService;
    private final ObjectMapper objectMapper;

    public RagController(
            KnowledgeBaseService knowledgeBaseService,
            RagChatService ragChatService,
            RagEvaluationService ragEvaluationService,
            UserService userService,
            ObjectMapper objectMapper) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.ragChatService = ragChatService;
        this.ragEvaluationService = ragEvaluationService;
        this.userService = userService;
        this.objectMapper = objectMapper;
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
     * 支持 mode=advanced（默认：查询重写 + 双路向量 + ES BM25 + RRF）、hybrid（双路 RRF 无重写）、naive（单路向量）或 bm25（纯 BM25）。
     * 事件流依次输出：event: meta -> event: citations -> 默认 data 文本流。
     */
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(
            @RequestParam("question") String question,
            @RequestParam(value = "fileName", required = false) String fileName,
            @RequestParam(value = "mode", defaultValue = "advanced") String mode,
            @RequestParam(value = "conversationId", required = false) String conversationId,
            @AuthenticationPrincipal Principal principal) {

        SseEmitter emitter = new SseEmitter(300000L);
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        Long userId = currentUser != null ? currentUser.getId() : null;

        RagChatService.RagStreamSession session = ragChatService.createRagStreamSession(
                question, userId, fileName, mode, conversationId);

        try {
            Map<String, Object> metaPayload = Map.of(
                    "mode", session.getMode(),
                    "rewrittenQuery", session.getRewrittenQuery() != null ? session.getRewrittenQuery() : question,
                    "hitCount", session.getCitations() != null ? session.getCitations().size() : 0,
                    "vectorCandidates", session.getVectorCandidateCount(),
                    "bm25Candidates", session.getBm25CandidateCount(),
                    "rerankApplied", session.isRerankApplied(),
                    "latencyMs", session.getRetrievalLatencyMs());
            emitter.send(SseEmitter.event()
                    .name("meta")
                    .data(objectMapper.writeValueAsString(metaPayload)));

            if (session.getCitations() != null && !session.getCitations().isEmpty()) {
                emitter.send(SseEmitter.event()
                        .name("citations")
                        .data(objectMapper.writeValueAsString(session.getCitations())));
            }
        } catch (Exception e) {
            log.warn("发送 RAG 元数据/引用事件失败: {}", e.getMessage());
        }

        session.getAnswerStream()
                .subscribe(
                        content -> {
                            try {
                                emitter.send(content);
                            } catch (Exception e) {
                                emitter.completeWithError(e);
                            }
                        },
                        emitter::completeWithError,
                        emitter::complete);

        return emitter;
    }

    /**
     * RAG 多策略消融实验评测接口（对比 bm25 / naive / hybrid / advanced 检索指标）
     */
    @PostMapping("/evaluate")
    public ResponseEntity<?> evaluateRetrieval(
            @RequestBody(required = false) Map<String, Object> body,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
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
                generationSampleLimit = Math.max(1, Math.min(10, n.intValue()));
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
        try {
            return ResponseEntity.ok(ragEvaluationService.evaluate(
                    currentUser.getId(), modes, customCases, topK, includeGenerationEval, generationSampleLimit));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", e.getMessage()));
        }
    }
}

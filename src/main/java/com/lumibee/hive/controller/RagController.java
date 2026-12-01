package com.lumibee.hive.controller;

import com.lumibee.hive.service.KnowledgeBaseService;
import com.lumibee.hive.service.RagChatService;
import lombok.extern.log4j.Log4j2;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/ai/rag")
@Log4j2
public class RagController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final RagChatService ragChatService;

    public RagController(KnowledgeBaseService knowledgeBaseService, RagChatService ragChatService) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.ragChatService = ragChatService;
    }

    /**
     * 上传文档构建知识库
     */
    @PostMapping("/upload")
    public ResponseEntity<String> uploadDocument(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body("上传文件不能为空");
        }
        String originalFilename = StringUtils.cleanPath(
                file.getOriginalFilename() != null ? file.getOriginalFilename() : "");
        if (!originalFilename.toLowerCase().endsWith(".pdf")) {
            return ResponseEntity.badRequest().body("仅支持上传 PDF 格式文档");
        }
        try (InputStream is = file.getInputStream()) {
            byte[] header = new byte[5];
            if (is.read(header) < 5 || !"%PDF-".equals(new String(header, StandardCharsets.US_ASCII))) {
                return ResponseEntity.badRequest().body("无效的 PDF 文件内容");
            }
        } catch (Exception e) {
            return ResponseEntity.badRequest().body("无法读取上传文件");
        }

        try {
            knowledgeBaseService.processAndStorePdf(file);
            return ResponseEntity.ok("文档【" + originalFilename + "】处理并向量化成功！");
        } catch (Exception e) {
            log.error("RAG 文档处理失败: {}", originalFilename, e);
            return ResponseEntity.internalServerError().body("文档处理失败，请稍后重试");
        }
    }

    /**
     * 知识库流式问答接口 (SSE)
     */
    @GetMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamChat(
            @RequestParam("question") String question,
            @RequestParam(value = "fileName", required = false) String fileName) {

        SseEmitter emitter = new SseEmitter(300000L); // 5 minutes timeout

        ragChatService.streamAskWithKnowledgeBase(question, fileName)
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
}
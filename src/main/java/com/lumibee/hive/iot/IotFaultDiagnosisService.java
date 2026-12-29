package com.lumibee.hive.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.itextpdf.io.font.PdfEncodings;
import com.itextpdf.kernel.font.PdfFont;
import com.itextpdf.kernel.font.PdfFontFactory;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.layout.Document;
import com.itextpdf.layout.element.Paragraph;
import com.lumibee.hive.config.SlugGenerator;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.service.RagChatService;
import com.lumibee.hive.service.SyncOutboxService;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 物联网故障诊断闭环服务：联动 RAG 流式排障溯源、沉淀社区技术文章触发 Outbox 回流、导出 PDF 报告。
 */
@Service
@Log4j2
public class IotFaultDiagnosisService {

    private static final ExecutorService DIAG_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final MqttTelemetryGatewayService gatewayService;
    private final ObjectProvider<RagChatService> ragChatServiceProvider;
    private final ObjectProvider<ArticleMapper> articleMapperProvider;
    private final ObjectProvider<SyncOutboxService> outboxServiceProvider;
    private final ObjectMapper objectMapper;

    public IotFaultDiagnosisService(
            MqttTelemetryGatewayService gatewayService,
            ObjectProvider<RagChatService> ragChatServiceProvider,
            ObjectProvider<ArticleMapper> articleMapperProvider,
            ObjectProvider<SyncOutboxService> outboxServiceProvider,
            ObjectMapper objectMapper) {
        this.gatewayService = gatewayService;
        this.ragChatServiceProvider = ragChatServiceProvider;
        this.articleMapperProvider = articleMapperProvider;
        this.outboxServiceProvider = outboxServiceProvider;
        this.objectMapper = objectMapper;
    }

    public SseEmitter streamDiagnosis(long faultId, Long userId) {
        SseEmitter emitter = new SseEmitter(180_000L);
        IotFaultEvent fault = gatewayService.getFault(faultId);
        if (fault == null) {
            sendSafeEvent(emitter, "error", Map.of("code", "FAULT_NOT_FOUND", "message", "故障工单不存在"));
            emitter.complete();
            return emitter;
        }

        AtomicBoolean terminated = new AtomicBoolean(false);
        AtomicReference<Disposable> subRef = new AtomicReference<>();
        Runnable cleanup = () -> {
            terminated.set(true);
            Disposable d = subRef.getAndSet(null);
            if (d != null && !d.isDisposed()) {
                d.dispose();
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            safeComplete(emitter);
        });
        emitter.onError(ex -> cleanup.run());

        CompletableFuture.runAsync(() -> {
            String query = buildDiagnosticQuestion(fault);
            RagChatService ragChat = ragChatServiceProvider != null ? ragChatServiceProvider.getIfAvailable() : null;
            if (ragChat == null) {
                String fallback = buildFallbackReport(fault);
                fault.setAiDiagnosis(fallback);
                fault.setStatus("DIAGNOSED");
                gatewayService.saveFault(fault);
                sendSafeEvent(emitter, "delta", Map.of("text", fallback));
                safeComplete(emitter);
                return;
            }
            try {
                RagChatService.RagStreamSession session = ragChat.createRagStreamSession(
                        query, userId, null, "advanced", null, null, true);
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("faultId", fault.getId());
                meta.put("deviceId", fault.getDeviceId());
                meta.put("faultType", fault.getFaultType());
                meta.put("query", query);
                meta.put("routeType", session.getRouteType());
                meta.put("latencyMs", session.getRetrievalLatencyMs());
                sendSafeEvent(emitter, "meta", meta);
                if (session.getCitations() != null && !session.getCitations().isEmpty()) {
                    sendSafeEvent(emitter, "citations", session.getCitations());
                }

                StringBuilder buf = new StringBuilder();
                Disposable disposable = session.getAnswerStream().subscribe(
                        chunk -> {
                            if (terminated.get() || chunk == null) return;
                            buf.append(chunk);
                            if (!sendSafeEvent(emitter, "delta", Map.of("text", chunk))) {
                                cleanup.run();
                                safeComplete(emitter);
                            }
                        },
                        err -> {
                            String fallback = buf.isEmpty() ? buildFallbackReport(fault) : buf.toString();
                            fault.setAiDiagnosis(fallback);
                            fault.setStatus("DIAGNOSED");
                            gatewayService.saveFault(fault);
                            sendSafeEvent(emitter, "error", Map.of(
                                    "code", "DIAG_STREAM_ERROR",
                                    "message", err.getMessage() != null ? err.getMessage() : "诊断流异常"));
                            safeComplete(emitter);
                            cleanup.run();
                        },
                        () -> {
                            if (!buf.isEmpty()) {
                                fault.setAiDiagnosis(buf.toString());
                                fault.setStatus("DIAGNOSED");
                                gatewayService.saveFault(fault);
                            }
                            safeComplete(emitter);
                            cleanup.run();
                        });
                subRef.set(disposable);
                if (terminated.get() && !disposable.isDisposed()) {
                    disposable.dispose();
                }
            } catch (Exception e) {
                log.warn("故障 RAG 流式诊断降级: {}", e.getMessage());
                String fallback = buildFallbackReport(fault);
                fault.setAiDiagnosis(fallback);
                fault.setStatus("DIAGNOSED");
                gatewayService.saveFault(fault);
                sendSafeEvent(emitter, "delta", Map.of("text", fallback));
                safeComplete(emitter);
                cleanup.run();
            }
        }, DIAG_EXECUTOR);

        return emitter;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> publishFaultAsArticle(long faultId, Long userId) {
        IotFaultEvent fault = gatewayService.getFault(faultId);
        if (fault == null) {
            throw new IllegalArgumentException("故障工单不存在: " + faultId);
        }
        ArticleMapper articleMapper = articleMapperProvider != null ? articleMapperProvider.getIfAvailable() : null;
        if (articleMapper == null) {
            throw new IllegalStateException("文章存储服务不可用");
        }

        String title = String.format("【故障复盘】%s - %s 排障记录", fault.getDeviceId(), fault.getFaultType());
        String content = "## 故障概要\n\n"
                + "- 节点ID: `" + fault.getDeviceId() + "`\n"
                + "- 故障类型: `" + fault.getFaultType() + "`\n"
                + "- 严重级别: `" + fault.getSeverity() + "`\n"
                + "- 告警摘要: " + fault.getSummary() + "\n"
                + (fault.getRawFrameHex() != null ? "- 原始报文: `" + fault.getRawFrameHex() + "`\n" : "")
                + "\n## 诊断报告与根因分析\n\n"
                + (fault.getAiDiagnosis() != null && !fault.getAiDiagnosis().isBlank()
                        ? fault.getAiDiagnosis()
                        : buildFallbackReport(fault));

        Article article = new Article();
        article.setUserId(userId);
        article.setTitle(title);
        article.setSlug(SlugGenerator.generateSlug(title) + "-" + System.currentTimeMillis());
        article.setExcerpt(fault.getSummary());
        article.setContent(content);
        article.setStatus(Article.ArticleStatus.published);
        article.setDeleted(0);
        article.setLikes(0);
        article.setViewCount(0);
        article.setSyncVersion(1L);
        article.setPointsAwarded(1);
        article.setGmtCreate(LocalDateTime.now());
        article.setGmtModified(LocalDateTime.now());
        articleMapper.insert(article);

        SyncOutboxService outbox = outboxServiceProvider != null ? outboxServiceProvider.getIfAvailable() : null;
        if (outbox != null && article.getArticleId() != null) {
            outbox.enqueueArticleSync(userId, article.getArticleId(), 1L, false);
        }

        fault.setPublishedArticleId(article.getArticleId());
        fault.setStatus("PUBLISHED");
        fault.setResolvedAt(LocalDateTime.now());
        gatewayService.saveFault(fault);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("faultId", fault.getId());
        resp.put("articleId", article.getArticleId());
        resp.put("slug", article.getSlug());
        resp.put("title", article.getTitle());
        return resp;
    }

    public byte[] exportFaultReportPdf(long faultId) {
        IotFaultEvent fault = gatewayService.getFault(faultId);
        if (fault == null) {
            throw new IllegalArgumentException("故障工单不存在: " + faultId);
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PdfWriter writer = new PdfWriter(out);
            PdfDocument pdf = new PdfDocument(writer);
            Document doc = new Document(pdf);
            try {
                PdfFont cjk = PdfFontFactory.createFont("STSong-Light", "UniGB-UCS2-H");
                doc.setFont(cjk);
            } catch (Exception ignored) {
                try {
                    doc.setFont(PdfFontFactory.createFont(PdfEncodings.WINANSI));
                } catch (Exception ignored2) {
                    // default font
                }
            }
            doc.add(new Paragraph("HiveLumi IoT Fault Diagnosis Report").setFontSize(16));
            doc.add(new Paragraph("Fault ID: #" + fault.getId()));
            doc.add(new Paragraph("Device ID: " + fault.getDeviceId()));
            doc.add(new Paragraph("Fault Type: " + fault.getFaultType() + " (" + fault.getSeverity() + ")"));
            doc.add(new Paragraph("Status: " + fault.getStatus()));
            doc.add(new Paragraph("Summary: " + fault.getSummary()));
            if (fault.getRawFrameHex() != null) {
                doc.add(new Paragraph("Raw Frame (HEX): " + fault.getRawFrameHex()));
            }
            doc.add(new Paragraph("Diagnostic Query: " + (fault.getSuggestedRagQuery() != null ? fault.getSuggestedRagQuery() : "-")));
            doc.add(new Paragraph("Diagnosis Detail:"));
            String body = (fault.getAiDiagnosis() != null && !fault.getAiDiagnosis().isBlank())
                    ? fault.getAiDiagnosis()
                    : buildFallbackReport(fault);
            doc.add(new Paragraph(body));
            doc.close();
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("导出 PDF 诊断报告失败: " + e.getMessage(), e);
        }
    }

    private String buildDiagnosticQuestion(IotFaultEvent fault) {
        String hint = fault.getSuggestedRagQuery() != null ? fault.getSuggestedRagQuery() : "";
        return String.format("边缘节点 %s 发生 %s 故障（%s）。%s 请结合知识库文档分析根因并给出分步排查与修复建议。",
                fault.getDeviceId(), fault.getFaultType(), fault.getSummary(), hint);
    }

    private String buildFallbackReport(IotFaultEvent fault) {
        return switch (fault.getFaultType()) {
            case IotAnomalyDetector.FAULT_RS485_CRC ->
                    "1. 检查 RS-485 总线两端 120Ω 终端电阻及 A/B 线序；\n2. 核对波特率、校验位与 MAX485 DE/RE 切换延时；\n3. 用示波器确认差分信号边沿无振铃过冲。";
            case IotAnomalyDetector.FAULT_RECONNECT_STORM ->
                    "1. 检查 KeepAlive 参数（建议 60~120s）与 Broker 1.5 倍超时；\n2. 启用指数退避 + ±20% 随机抖动重连；\n3. 排查 ESP32 堆内存泄漏与 TLS 会话复用。";
            case IotAnomalyDetector.FAULT_COAP_PACKET_LOSS ->
                    "1. 排查 UDP 链路 MTU 分片与 NAT 映射超时；\n2. 调整 CoAP CON ACK_TIMEOUT=2s 与最大重传次数；\n3. 必要时启用 Block-wise 分块传输。";
            default ->
                    "1. 校验 SHT3x I2C 上拉电阻与供电纹波；\n2. 对读取原始数据执行 CRC-8 校验并丢弃异常尖峰；\n3. 核查传感器地址与总线时钟频率。";
        };
    }

    private boolean sendSafeEvent(SseEmitter emitter, String name, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(name).data(objectMapper.writeValueAsString(payload)));
            return true;
        } catch (Exception e) {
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
}

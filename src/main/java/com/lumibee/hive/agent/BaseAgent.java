package com.lumibee.hive.agent;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.service.RagConversationService;
import com.lumibee.hive.tools.AgentUserContext;
import lombok.Data;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Data
@Log4j2
public abstract class BaseAgent {

    private static final ExecutorService AGENT_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final ObjectMapper EVENT_MAPPER = new ObjectMapper();

    public record AgentEvent(String type, Object payload) {
    }

    private String name;
    private String systemPrompt;
    private String nextStepPrompt;
    private AgentState state = AgentState.IDLE;
    private int maxSteps = 8;
    private int currentStep = 0;
    private ChatClient chatClient;
    private List<Message> messageList = new ArrayList<>();
    private int duplicateThreshold = 2;
    private Consumer<String> turnCompletedCallback;

    public void loadHistory(List<RagConversationService.ChatTurn> turns) {
        if (turns == null || turns.isEmpty()) {
            return;
        }
        int start = Math.max(0, turns.size() - 4);
        for (int i = start; i < turns.size(); i++) {
            RagConversationService.ChatTurn turn = turns.get(i);
            if (turn.getUserQuestion() != null && !turn.getUserQuestion().isBlank()) {
                this.messageList.add(new UserMessage(turn.getUserQuestion()));
            }
            if (turn.getAssistantAnswer() != null && !turn.getAssistantAnswer().isBlank()) {
                String ans = turn.getAssistantAnswer();
                if (ans.length() > 600) {
                    ans = ans.substring(0, 600) + "...";
                }
                this.messageList.add(new AssistantMessage(ans));
            }
        }
    }

    public void onTurnCompleted(Consumer<String> callback) {
        this.turnCompletedCallback = callback;
    }

    public SseEmitter runStream(String userPrompt) {
        return runStream(userPrompt, null);
    }

    public SseEmitter runStream(String userPrompt, Long userId) {
        SseEmitter emitter = new SseEmitter(5 * 60 * 1000L);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        Runnable cancelCallback = () -> {
            cancelled.set(true);
            if (this.state == AgentState.RUNNING) {
                this.state = AgentState.FINISHED;
            }
        };

        emitter.onTimeout(() -> {
            cancelCallback.run();
            this.cleanup();
            log.warn("Agent SSE connection timed out.");
        });

        emitter.onCompletion(() -> {
            cancelCallback.run();
            this.cleanup();
            log.info("Agent SSE connection completed.");
        });

        emitter.onError(ex -> {
            cancelCallback.run();
            this.cleanup();
        });

        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        CompletableFuture.runAsync(() -> {
            ClassLoader originalClassLoader = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(contextClassLoader);
            AgentUserContext.setCurrentUserId(userId);
            try {
                if (this.state != AgentState.IDLE) {
                    emitEvent(emitter, "delta", Map.of("text", "错误，无法从状态运行代理：" + this.state), cancelled);
                    safeComplete(emitter);
                    return;
                }
                if (StrUtil.isBlank(userPrompt)) {
                    emitEvent(emitter, "delta", Map.of("text", "错误，无法使用空提示运行代理"), cancelled);
                    safeComplete(emitter);
                    return;
                }

                this.state = AgentState.RUNNING;
                messageList.add(new UserMessage(userPrompt));
                StringBuilder finalAnswerBuffer = new StringBuilder();

                Consumer<AgentEvent> eventSink = event -> {
                    if (event != null && !cancelled.get()) {
                        if ("delta".equals(event.type()) && event.payload() instanceof Map<?, ?> map) {
                            Object txt = map.get("text");
                            if (txt != null) {
                                finalAnswerBuffer.append(txt);
                            }
                        }
                        emitEvent(emitter, event.type(), event.payload(), cancelled);
                    }
                };

                try {
                    for (int i = 0; i < maxSteps && state == AgentState.RUNNING && !cancelled.get(); i++) {
                        int stepNumber = i + 1;
                        currentStep = stepNumber;
                        log.info("Executing step {}/{}", stepNumber, maxSteps);
                        emitEvent(emitter, "status",
                                Map.of("step", stepNumber, "stage", "thinking", "message", "正在思考第 " + stepNumber + " 步..."),
                                cancelled);

                        boolean streamedTextInStep = stepStream(eventSink, cancelled);

                        if (state == AgentState.RUNNING && isStuck()) {
                            handleStuckState();
                        }

                        if (!streamedTextInStep && (state == AgentState.FINISHED || state == AgentState.ERROR)) {
                            String fallbackText = getFallbackFinalText();
                            if (StrUtil.isNotBlank(fallbackText)) {
                                eventSink.accept(new AgentEvent("delta", Map.of("text", fallbackText)));
                            }
                        }
                    }

                    if (state == AgentState.RUNNING && currentStep >= maxSteps) {
                        this.state = AgentState.FINISHED;
                    }
                    if (!cancelled.get() && state == AgentState.FINISHED
                            && turnCompletedCallback != null && !finalAnswerBuffer.isEmpty()) {
                        try {
                            turnCompletedCallback.accept(finalAnswerBuffer.toString());
                        } catch (Exception cbEx) {
                            log.warn("Agent 会话持久化回调异常: {}", cbEx.getMessage());
                        }
                    }
                    safeComplete(emitter);
                } catch (Exception e) {
                    this.state = AgentState.ERROR;
                    log.error("智能体执行步骤时出错: {}", e.getMessage(), e);
                    emitEvent(emitter, "delta", Map.of("text", "执行步骤时出错: " + e.getMessage()), cancelled);
                    safeComplete(emitter);
                } finally {
                    cleanup();
                }

            } catch (Exception e) {
                try {
                    emitter.completeWithError(e);
                } catch (Exception ignored) {
                    // ignore
                }
            } finally {
                AgentUserContext.clear();
                Thread.currentThread().setContextClassLoader(originalClassLoader);
            }
        }, AGENT_EXECUTOR);

        return emitter;
    }

    public abstract String step();

    protected boolean stepStream(Consumer<AgentEvent> eventSink, AtomicBoolean cancelled) {
        String stepResult = step();
        if (StrUtil.isNotBlank(stepResult)) {
            if (state == AgentState.FINISHED || state == AgentState.ERROR) {
                eventSink.accept(new AgentEvent("delta", Map.of("text", stepResult)));
                return true;
            }
            eventSink.accept(new AgentEvent("status",
                    Map.of("step", currentStep, "stage", "acting", "message", stepResult)));
        }
        return false;
    }

    protected String getFallbackFinalText() {
        return "";
    }

    private void emitEvent(SseEmitter emitter, String eventName, Object payload, AtomicBoolean cancelled) {
        if (cancelled.get()) {
            return;
        }
        try {
            String json = EVENT_MAPPER.writeValueAsString(payload);
            emitter.send(SseEmitter.event().name(eventName).data(json));
        } catch (Exception e) {
            cancelled.set(true);
            log.debug("Agent SSE 发送中断（客户端可能已关闭连接）: {}", e.getMessage());
        }
    }

    private void safeComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // already completed
        }
    }

    protected void cleanup() {
        this.state = AgentState.IDLE;
        this.currentStep = 0;
        this.messageList.clear();
    }

    protected void handleStuckState() {
        String stuckPrompt = "监测到重复响应，请直接基于已有信息总结并结束任务。";
        this.nextStepPrompt = stuckPrompt + "\n" + (this.nextStepPrompt != null ? this.nextStepPrompt : "");
    }

    protected boolean isStuck() {
        List<Message> messages = this.messageList;
        if (messages.size() < 2) {
            return false;
        }

        Message lastMessage = messages.get(messages.size() - 1);
        if (lastMessage.getText() == null || lastMessage.getText().isEmpty()) {
            return false;
        }

        int duplicateCount = 0;
        for (int i = messages.size() - 2; i >= 0; i--) {
            Message msg = messages.get(i);
            if (msg.getMessageType() == MessageType.ASSISTANT && lastMessage.getText().equals(msg.getText())) {
                duplicateCount++;
            }
        }

        return duplicateCount >= this.duplicateThreshold;
    }
}

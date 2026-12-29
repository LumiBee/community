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
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
    private final AtomicReference<AgentState> stateRef = new AtomicReference<>(AgentState.IDLE);
    private int maxSteps = 8;
    private volatile int currentStep = 0;
    private ChatClient chatClient;
    private List<Message> messageList = new ArrayList<>();
    private final List<String> recentActionSignatures = new ArrayList<>();
    private int duplicateThreshold = 2;
    private boolean stuckWarningPending = false;
    private Consumer<String> turnCompletedCallback;

    public AgentState getState() {
        return stateRef.get();
    }

    public void setState(AgentState state) {
        this.stateRef.set(state != null ? state : AgentState.IDLE);
    }

    protected void recordActionSignature(String signature) {
        if (signature != null && !signature.isBlank()) {
            recentActionSignatures.add(signature);
        }
    }

    protected boolean consumeStuckWarningPending() {
        if (stuckWarningPending) {
            stuckWarningPending = false;
            return true;
        }
        return false;
    }

    protected void onCancelRequested() {
        // 子类可覆盖以中断正在运行的工具或上游流
    }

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
        AtomicReference<Future<?>> workerRef = new AtomicReference<>();

        Runnable cancelCallback = () -> {
            if (cancelled.compareAndSet(false, true)) {
                onCancelRequested();
                Future<?> f = workerRef.get();
                if (f != null) {
                    f.cancel(true);
                }
            }
        };

        // 仅在工作线程 finally 中独占执行 cleanup()，杜绝容器线程并发清空 messageList
        emitter.onTimeout(() -> {
            cancelCallback.run();
            log.warn("Agent SSE connection timed out.");
        });
        emitter.onCompletion(cancelCallback);
        emitter.onError(ex -> cancelCallback.run());

        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        Future<?> worker = AGENT_EXECUTOR.submit(() -> {
            ClassLoader originalClassLoader = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(contextClassLoader);
            AgentUserContext.setCurrentUserId(userId);
            try {
                if (getState() != AgentState.IDLE) {
                    emitEvent(emitter, "error",
                            Map.of("code", "INVALID_STATE", "message", "错误，无法从状态运行代理：" + getState()),
                            cancelled);
                    safeComplete(emitter);
                    return;
                }
                if (StrUtil.isBlank(userPrompt)) {
                    emitEvent(emitter, "error",
                            Map.of("code", "EMPTY_PROMPT", "message", "错误，无法使用空提示运行代理"),
                            cancelled);
                    safeComplete(emitter);
                    return;
                }

                setState(AgentState.RUNNING);
                messageList.add(new UserMessage(userPrompt));
                StringBuilder finalAnswerBuffer = new StringBuilder();
                boolean stuckEscalated = false;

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
                    for (int i = 0; i < maxSteps && getState() == AgentState.RUNNING && !cancelled.get(); i++) {
                        int stepNumber = i + 1;
                        currentStep = stepNumber;
                        log.info("Executing step {}/{}", stepNumber, maxSteps);
                        emitEvent(emitter, "status",
                                Map.of("step", stepNumber, "stage", "thinking", "message", "正在思考第 " + stepNumber + " 步..."),
                                cancelled);

                        boolean streamedTextInStep = stepStream(eventSink, cancelled);

                        if (getState() == AgentState.RUNNING && isStuck()) {
                            if (stuckEscalated) {
                                setState(AgentState.FINISHED);
                                eventSink.accept(new AgentEvent("delta",
                                        Map.of("text", "\n\n检测到重复调用已停止继续循环，以上为目前收集到的分析结果。")));
                                streamedTextInStep = true;
                            } else {
                                handleStuckState();
                                stuckEscalated = true;
                            }
                        }

                        if (!streamedTextInStep && (getState() == AgentState.FINISHED || getState() == AgentState.ERROR)) {
                            String fallbackText = getFallbackFinalText();
                            if (StrUtil.isNotBlank(fallbackText)) {
                                eventSink.accept(new AgentEvent("delta", Map.of("text", fallbackText)));
                            }
                        }
                    }

                    if (getState() == AgentState.RUNNING && currentStep >= maxSteps && !cancelled.get()) {
                        setState(AgentState.FINISHED);
                        String fallbackText = getFallbackFinalText();
                        String suffix = StrUtil.isNotBlank(fallbackText)
                                ? fallbackText
                                : "已达到最大推理步数限制，请尝试缩小问题范围后重试。";
                        if (finalAnswerBuffer.isEmpty()) {
                            eventSink.accept(new AgentEvent("delta", Map.of("text", suffix)));
                        }
                    }

                    if (!cancelled.get() && getState() == AgentState.FINISHED
                            && turnCompletedCallback != null && !finalAnswerBuffer.isEmpty()) {
                        try {
                            turnCompletedCallback.accept(finalAnswerBuffer.toString());
                        } catch (Exception cbEx) {
                            log.warn("Agent 会话持久化回调异常: {}", cbEx.getMessage());
                        }
                    }
                    safeComplete(emitter);
                } catch (Exception e) {
                    setState(AgentState.ERROR);
                    log.error("智能体执行步骤时出错: {}", e.getMessage(), e);
                    emitEvent(emitter, "error",
                            Map.of("code", "AGENT_ERROR", "message", "执行步骤时出错: " + e.getMessage()),
                            cancelled);
                    safeComplete(emitter);
                } finally {
                    cleanup();
                }
            } finally {
                AgentUserContext.clear();
                Thread.currentThread().setContextClassLoader(originalClassLoader);
            }
        });
        workerRef.set(worker);
        return emitter;
    }

    public abstract String step();

    protected boolean stepStream(Consumer<AgentEvent> eventSink, AtomicBoolean cancelled) {
        String stepResult = step();
        if (StrUtil.isNotBlank(stepResult)) {
            if (getState() == AgentState.FINISHED || getState() == AgentState.ERROR) {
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
            onCancelRequested();
            log.debug("Agent SSE 发送中断（客户端可能已关闭连接）: {}", e.getMessage());
        }
    }

    private void safeComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
        }
    }

    protected void cleanup() {
        setState(AgentState.IDLE);
        this.currentStep = 0;
        this.stuckWarningPending = false;
        this.recentActionSignatures.clear();
        this.messageList.clear();
    }

    protected void handleStuckState() {
        this.stuckWarningPending = true;
    }

    protected boolean isStuck() {
        if (recentActionSignatures.size() < duplicateThreshold) {
            return false;
        }
        String last = recentActionSignatures.get(recentActionSignatures.size() - 1);
        int count = 0;
        for (int i = recentActionSignatures.size() - 1; i >= 0; i--) {
            if (last.equals(recentActionSignatures.get(i))) {
                count++;
            }
        }
        return count >= duplicateThreshold;
    }
}

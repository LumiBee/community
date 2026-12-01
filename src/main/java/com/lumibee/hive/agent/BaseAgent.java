package com.lumibee.hive.agent;

import cn.hutool.core.util.StrUtil;
import lombok.Data;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Data
@Log4j2
public abstract class BaseAgent {

    private static final ExecutorService AGENT_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private String name;
    private String systemPrompt;
    private String nextStepPrompt;
    private AgentState state = AgentState.IDLE;
    private int maxSteps = 8;
    private int currentStep = 0;
    private ChatClient chatClient;
    private List<Message> messageList = new ArrayList<>();
    private int duplicateThreshold = 2;

    public SseEmitter runStream(String userPrompt) {
        SseEmitter emitter = new SseEmitter(5 * 60 * 1000L);

        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        CompletableFuture.runAsync(() -> {
            ClassLoader originalClassLoader = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(contextClassLoader);
            try {
                if (this.state != AgentState.IDLE) {
                    emitter.send("错误，无法从状态运行代理：" + this.state);
                    emitter.complete();
                    return;
                }
                if (StrUtil.isBlank(userPrompt)) {
                    emitter.send("错误，无法使用空提示运行代理");
                    emitter.complete();
                    return;
                }

                this.state = AgentState.RUNNING;
                messageList.add(new UserMessage(userPrompt));

                try {
                    for (int i = 0; i < maxSteps && state == AgentState.RUNNING; i++) {
                        int stepNumber = i + 1;
                        currentStep = stepNumber;
                        log.info("Executing step {}/{}", stepNumber, maxSteps);

                        String stepResult = step();

                        if (state == AgentState.RUNNING && isStuck()) {
                            handleStuckState();
                        }

                        if (StrUtil.isNotBlank(stepResult)) {
                            // 直接答复（已结束）时只输出干净正文；中间工具调用步骤仅简要输出结构化结果
                            if (state == AgentState.FINISHED || state == AgentState.ERROR) {
                                emitter.send(stepResult);
                            } else {
                                emitter.send("步骤 " + stepNumber + " 结果: " + stepResult + "\n");
                            }
                        }
                    }

                    if (state == AgentState.RUNNING && currentStep >= maxSteps) {
                        this.state = AgentState.FINISHED;
                    }
                    emitter.complete();
                } catch (Exception e) {
                    this.state = AgentState.ERROR;
                    log.error("智能体执行步骤时出错: {}", e.getMessage(), e);
                    try {
                        emitter.send("执行步骤时出错: " + e.getMessage());
                        emitter.complete();
                    } catch (Exception ex) {
                        emitter.completeWithError(ex);
                    }
                } finally {
                    cleanup();
                }

            } catch (Exception e) {
                emitter.completeWithError(e);
            } finally {
                Thread.currentThread().setContextClassLoader(originalClassLoader);
            }
        }, AGENT_EXECUTOR);

        emitter.onTimeout(() -> {
            this.state = AgentState.ERROR;
            this.cleanup();
            log.warn("SSE connection timed out.");
        });

        emitter.onCompletion(() -> {
            if (this.state == AgentState.RUNNING) {
                this.state = AgentState.FINISHED;
            }
            this.cleanup();
            log.info("SSE connection completed.");
        });

        return emitter;
    }

    public abstract String step();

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

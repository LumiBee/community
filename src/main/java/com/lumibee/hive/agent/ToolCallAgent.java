package com.lumibee.hive.agent;

import cn.hutool.core.collection.CollUtil;
import com.lumibee.hive.tools.AgentUserContext;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@EqualsAndHashCode(callSuper = true)
@Data
@Log4j2
public class ToolCallAgent extends ReActAgent {

    private static final int MAX_CONTEXT_BUDGET_CHARS = 16_000;
    private static final int MAX_TOOL_RESPONSE_CHARS = 2_400;
    private static final long TOOL_EXECUTION_TIMEOUT_SECONDS = 20L;
    private static final ExecutorService TOOL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final ToolCallback[] availableTools;
    private ChatResponse toolCallChatResponse;
    private final ToolCallingManager toolCallingManager;
    private final ChatOptions chatOptions;
    private String lastAssistantText = "";

    public ToolCallAgent(ToolCallback[] availableTools) {
        super();
        this.availableTools = availableTools;
        this.toolCallingManager = ToolCallingManager.builder().build();
        this.chatOptions = ToolCallingChatOptions.builder()
                .internalToolExecutionEnabled(false)
                .build();
    }

    @Override
    protected String getLastAssistantText() {
        return this.lastAssistantText;
    }

    @Override
    protected String getFallbackFinalText() {
        return this.lastAssistantText;
    }

    @Override
    protected boolean stepStream(Consumer<AgentEvent> eventSink, AtomicBoolean cancelled) {
        if (getCurrentStep() > 1 && getNextStepPrompt() != null && !getNextStepPrompt().isEmpty()) {
            getMessageList().add(new UserMessage(getNextStepPrompt()));
        }
        trimHistoryToBudget(MAX_CONTEXT_BUDGET_CHARS);
        Prompt prompt = new Prompt(getMessageList(), chatOptions);
        AtomicBoolean streamedAnyDelta = new AtomicBoolean(false);
        AtomicReference<ChatResponse> aggregatedRef = new AtomicReference<>();

        try {
            Flux<ChatResponse> rawStream = getChatClient().prompt(prompt)
                    .system(getSystemPrompt())
                    .toolCallbacks(availableTools)
                    .stream()
                    .chatResponse();

            new MessageAggregator().aggregate(rawStream, aggregatedRef::set)
                    .takeWhile(ignored -> !cancelled.get())
                    .doOnNext(chunk -> {
                        if (chunk == null || chunk.getResult() == null || chunk.getResult().getOutput() == null) {
                            return;
                        }
                        AssistantMessage out = chunk.getResult().getOutput();
                        String delta = out.getText();
                        if ((out.getToolCalls() == null || out.getToolCalls().isEmpty())
                                && delta != null && !delta.isEmpty()) {
                            streamedAnyDelta.set(true);
                            eventSink.accept(new AgentEvent("delta", Map.of("text", delta)));
                        }
                    })
                    .blockLast();

            if (cancelled.get()) {
                setState(AgentState.FINISHED);
                return streamedAnyDelta.get();
            }

            ChatResponse chatResponse = aggregatedRef.get();
            if (chatResponse == null || chatResponse.getResult() == null || chatResponse.getResult().getOutput() == null) {
                setState(AgentState.FINISHED);
                return streamedAnyDelta.get();
            }

            this.toolCallChatResponse = chatResponse;
            AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
            this.lastAssistantText = assistantMessage.getText() != null ? assistantMessage.getText() : "";
            List<AssistantMessage.ToolCall> toolCallList = assistantMessage.getToolCalls();
            log.info("{} 流式 think 完成，选择 {} 个工具", getName(), toolCallList.size());

            if (toolCallList.isEmpty()) {
                getMessageList().add(assistantMessage);
                setState(AgentState.FINISHED);
                return streamedAnyDelta.get();
            }

            List<String> toolNames = toolCallList.stream().map(AssistantMessage.ToolCall::name).toList();
            eventSink.accept(new AgentEvent("tool_call",
                    Map.of("step", getCurrentStep(), "tools", toolNames)));

            String actResult = act();
            String preview = actResult != null ? actResult.replaceAll("\\s+", " ").trim() : "";
            if (preview.length() > 160) {
                preview = preview.substring(0, 160) + "...";
            }
            eventSink.accept(new AgentEvent("tool_result",
                    Map.of("step", getCurrentStep(), "tools", toolNames, "preview", preview)));

            return streamedAnyDelta.get();
        } catch (Exception e) {
            log.error("{} 流式 step 执行异常: {}", this.getName(), e.getMessage());
            this.lastAssistantText = "抱歉，AI 助手暂时无法完成思考：" + e.getMessage();
            getMessageList().add(new AssistantMessage(this.lastAssistantText));
            setState(AgentState.ERROR);
            return false;
        }
    }

    @Override
    public boolean think() {
        // 仅在执行过工具后的后续步骤注入下一步引导提示，避免首轮对话强迫调用工具
        if (getCurrentStep() > 1 && getNextStepPrompt() != null && !getNextStepPrompt().isEmpty()) {
            UserMessage userMessage = new UserMessage(getNextStepPrompt());
            getMessageList().add(userMessage);
        }
        trimHistoryToBudget(MAX_CONTEXT_BUDGET_CHARS);
        List<Message> messageList = getMessageList();
        Prompt prompt = new Prompt(messageList, chatOptions);
        try {
            ChatResponse chatResponse = getChatClient().prompt(prompt)
                    .system(getSystemPrompt())
                    .toolCallbacks(availableTools)
                    .call()
                    .chatResponse();

            this.toolCallChatResponse = chatResponse;
            AssistantMessage assistantMessage = chatResponse.getResult().getOutput();

            String result = assistantMessage.getText();
            this.lastAssistantText = result != null ? result : "";
            List<AssistantMessage.ToolCall> toolCallList = assistantMessage.getToolCalls();
            log.info("{} 执行 think，选择了 {} 个工具", getName(), toolCallList.size());

            if (toolCallList.isEmpty()) {
                getMessageList().add(assistantMessage);
                setState(AgentState.FINISHED);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.error("{} 执行 think 方法时发生异常: {}", this.getName(), e.getMessage());
            this.lastAssistantText = "抱歉，AI 助手暂时无法完成思考：" + e.getMessage();
            getMessageList().add(new AssistantMessage(this.lastAssistantText));
            setState(AgentState.ERROR);
            return false;
        }
    }

    @Override
    public String act() {
        if (toolCallChatResponse == null || !toolCallChatResponse.hasToolCalls()) {
            setState(AgentState.FINISHED);
            return this.lastAssistantText;
        }

        Prompt prompt = new Prompt(getMessageList(), chatOptions);
        Long currentUserId = AgentUserContext.getCurrentUserId();
        CompletableFuture<ToolExecutionResult> future = CompletableFuture.supplyAsync(() -> {
            AgentUserContext.setCurrentUserId(currentUserId);
            try {
                return toolCallingManager.executeToolCalls(prompt, toolCallChatResponse);
            } finally {
                AgentUserContext.clear();
            }
        }, TOOL_EXECUTOR);

        ToolExecutionResult toolExecutionResult;
        try {
            toolExecutionResult = future.get(TOOL_EXECUTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            AssistantMessage assistantMsg = toolCallChatResponse.getResult().getOutput();
            getMessageList().add(assistantMsg);
            List<ToolResponseMessage.ToolResponse> timeoutResponses = assistantMsg.getToolCalls().stream()
                    .map(tc -> new ToolResponseMessage.ToolResponse(
                            tc.id(), tc.name(),
                            "工具调用超时（超过 " + TOOL_EXECUTION_TIMEOUT_SECONDS + " 秒），请基于已有信息或替代方案作答。"))
                    .toList();
            getMessageList().add(ToolResponseMessage.builder().responses(timeoutResponses).build());
            return "工具调用超时（>" + TOOL_EXECUTION_TIMEOUT_SECONDS + "s），已中止阻塞等待";
        } catch (Exception e) {
            throw new RuntimeException("工具执行失败: " + e.getMessage(), e);
        }

        setMessageList(new ArrayList<>(toolExecutionResult.conversationHistory()));

        ToolResponseMessage toolResponseMessage = (ToolResponseMessage) CollUtil.getLast(getMessageList());
        String results = toolResponseMessage.getResponses().stream()
                .map(response -> "工具 " + response.name() + " 执行结果: " + response.responseData())
                .collect(Collectors.joining("\n"));

        boolean terminateToolCalled = toolResponseMessage.getResponses().stream()
                .anyMatch(response -> "doTerminate".equals(response.name()));
        if (terminateToolCalled) {
            setState(AgentState.FINISHED);
        }

        log.info(results);
        if (terminateToolCalled
                && toolResponseMessage.getResponses().size() == 1
                && this.lastAssistantText != null
                && !this.lastAssistantText.isBlank()) {
            return this.lastAssistantText;
        }
        return results;
    }

    /**
     * 按字符预算裁剪历史消息窗口，同时保障带 toolCalls 的 AssistantMessage 与紧随其后的 ToolResponseMessage 原子成对保留或移除。
     */
    void trimHistoryToBudget(int maxTotalChars) {
        List<Message> messages = getMessageList();
        if (messages == null || messages.isEmpty()) {
            return;
        }
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (msg instanceof ToolResponseMessage trm) {
                boolean truncated = false;
                List<ToolResponseMessage.ToolResponse> trimmedResponses = new ArrayList<>(trm.getResponses().size());
                for (ToolResponseMessage.ToolResponse resp : trm.getResponses()) {
                    String data = resp.responseData();
                    if (data != null && data.length() > MAX_TOOL_RESPONSE_CHARS) {
                        data = data.substring(0, MAX_TOOL_RESPONSE_CHARS) + "...(已截断)";
                        truncated = true;
                    }
                    trimmedResponses.add(new ToolResponseMessage.ToolResponse(resp.id(), resp.name(), data));
                }
                if (truncated) {
                    messages.set(i, ToolResponseMessage.builder().responses(trimmedResponses).build());
                }
            }
        }

        while (messages.size() > 2 && computeTotalChars(messages) > maxTotalChars) {
            Message first = messages.get(0);
            if (first instanceof AssistantMessage am
                    && am.getToolCalls() != null && !am.getToolCalls().isEmpty()
                    && messages.size() > 2
                    && messages.get(1) instanceof ToolResponseMessage) {
                messages.remove(0);
                messages.remove(0);
            } else {
                messages.remove(0);
                while (!messages.isEmpty() && messages.get(0) instanceof ToolResponseMessage && messages.size() > 2) {
                    messages.remove(0);
                }
            }
        }
    }

    private int computeTotalChars(List<Message> messages) {
        int total = 0;
        for (Message msg : messages) {
            if (msg instanceof ToolResponseMessage trm) {
                for (ToolResponseMessage.ToolResponse resp : trm.getResponses()) {
                    if (resp.responseData() != null) {
                        total += resp.responseData().length();
                    }
                }
            } else if (msg.getText() != null) {
                total += msg.getText().length();
            }
        }
        return total;
    }
}

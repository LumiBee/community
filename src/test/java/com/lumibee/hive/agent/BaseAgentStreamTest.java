package com.lumibee.hive.agent;

import com.lumibee.hive.service.RagConversationService;
import com.lumibee.hive.tools.AgentUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaseAgentStreamTest {

    @AfterEach
    void tearDown() {
        AgentUserContext.clear();
    }

    @Test
    void runStreamPropagatesAndClearsAgentUserContextAcrossVirtualThread() throws Exception {
        AtomicLong capturedUserId = new AtomicLong(-1L);
        AtomicReference<String> emittedDelta = new AtomicReference<>();
        CountDownLatch cleanupLatch = new CountDownLatch(1);

        BaseAgent agent = new BaseAgent() {
            @Override
            public String step() {
                return "";
            }

            @Override
            protected boolean stepStream(Consumer<AgentEvent> eventSink, AtomicBoolean cancelled) {
                Long uid = AgentUserContext.getCurrentUserId();
                capturedUserId.set(uid != null ? uid : -1L);
                eventSink.accept(new AgentEvent("delta", java.util.Map.of("text", "ok")));
                emittedDelta.set("ok");
                setState(AgentState.FINISHED);
                return true;
            }

            @Override
            protected void cleanup() {
                super.cleanup();
                cleanupLatch.countDown();
            }
        };

        SseEmitter emitter = agent.runStream("测试上下文隔离", 12345L);
        assertNotNull(emitter);
        assertTrue(cleanupLatch.await(3, TimeUnit.SECONDS));
        assertEquals(12345L, capturedUserId.get());
        assertEquals("ok", emittedDelta.get());
        assertNull(AgentUserContext.getCurrentUserId());
    }

    @Test
    void loadsHistoryTriggersTurnCompletedCallbackAndTrimsToolCallPairsSafely() throws Exception {
        AtomicReference<String> persistedAnswer = new AtomicReference<>();
        CountDownLatch cleanupLatch = new CountDownLatch(1);

        BaseAgent agent = new BaseAgent() {
            @Override
            public String step() {
                return "";
            }

            @Override
            protected boolean stepStream(Consumer<AgentEvent> eventSink, AtomicBoolean cancelled) {
                assertEquals(3, getMessageList().size());
                eventSink.accept(new AgentEvent("delta", Map.of("text", "最终回复")));
                setState(AgentState.FINISHED);
                return true;
            }

            @Override
            protected void cleanup() {
                super.cleanup();
                cleanupLatch.countDown();
            }
        };

        agent.loadHistory(List.of(new RagConversationService.ChatTurn("上一轮问题", "上一轮回答")));
        agent.onTurnCompleted(persistedAnswer::set);
        agent.runStream("本轮追问", 88L);
        assertTrue(cleanupLatch.await(3, TimeUnit.SECONDS));
        assertEquals("最终回复", persistedAnswer.get());

        ToolCallAgent toolAgent = new ToolCallAgent(new ToolCallback[0]);
        AssistantMessage toolCallMsg = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "searchPersonalKnowledgeBase", "{}")))
                .build();
        ToolResponseMessage toolResp = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("call-1", "searchPersonalKnowledgeBase", "X".repeat(3000))))
                .build();
        toolAgent.getMessageList().add(new UserMessage("旧问题"));
        toolAgent.getMessageList().add(toolCallMsg);
        toolAgent.getMessageList().add(toolResp);
        toolAgent.getMessageList().add(new UserMessage("最新问题"));

        toolAgent.trimHistoryToBudget(1200);
        assertFalse(toolAgent.getMessageList().get(0) instanceof ToolResponseMessage);
        assertEquals("最新问题", toolAgent.getMessageList().get(toolAgent.getMessageList().size() - 1).getText());
    }
}

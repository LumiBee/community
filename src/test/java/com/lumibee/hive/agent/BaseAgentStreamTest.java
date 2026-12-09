package com.lumibee.hive.agent;

import com.lumibee.hive.tools.AgentUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}

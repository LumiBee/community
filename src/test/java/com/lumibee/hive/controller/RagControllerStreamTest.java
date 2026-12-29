package com.lumibee.hive.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.KnowledgeBaseService;
import com.lumibee.hive.service.RagChatService;
import com.lumibee.hive.service.RagConversationService;
import com.lumibee.hive.service.RagEvaluationService;
import com.lumibee.hive.service.UserService;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.security.Principal;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagControllerStreamTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    void streamChatReturnsEmitterImmediatelyAndDisposesSubscriptionOnTimeout() throws Exception {
        KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
        RagChatService ragChatService = mock(RagChatService.class);
        RagEvaluationService evalService = mock(RagEvaluationService.class);
        UserService userService = mock(UserService.class);
        RagConversationService convService = mock(RagConversationService.class);

        User user = new User();
        user.setId(1L);
        Principal principal = () -> "tester";
        when(userService.getCurrentUserFromPrincipal(principal)).thenReturn(user);

        CountDownLatch subscribedLatch = new CountDownLatch(1);
        CountDownLatch cancelledLatch = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        Flux<String> longStream = Flux.interval(Duration.ofMillis(40))
                .map(i -> "chunk-" + i)
                .doOnSubscribe(s -> subscribedLatch.countDown())
                .doOnCancel(() -> {
                    cancelled.set(true);
                    cancelledLatch.countDown();
                });

        RagChatService.RagStreamSession session = RagChatService.RagStreamSession.builder()
                .originalQuery("test")
                .rewrittenQuery("test")
                .mode("advanced")
                .vectorCandidateCount(2)
                .bm25CandidateCount(1)
                .rerankApplied(true)
                .retrievalLatencyMs(12L)
                .citations(List.of(RagCitationDTO.builder().index(1).sourceName("doc.md").docType("markdown").build()))
                .answerStream(longStream)
                .build();

        when(ragChatService.createRagStreamSession(
                any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(inv -> {
                    Thread.sleep(60); // 模拟检索耗时，验证 controller 线程不阻塞
                    return session;
                });

        RagController controller = new RagController(
                kbService, ragChatService, evalService, userService, new ObjectMapper(), providerOf(convService));

        HttpServletResponse response = mock(HttpServletResponse.class);
        long startNanos = System.nanoTime();
        SseEmitter emitter = controller.streamChat("test", null, "advanced", "conv-1", null, false, principal, response);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertNotNull(emitter);
        org.mockito.Mockito.verify(response).setHeader("X-Accel-Buffering", "no");
        assertTrue(elapsedMs < 50, "streamChat 应异步调度检索而非阻塞 HTTP 线程, 实际耗时: " + elapsedMs + "ms");
        assertTrue(subscribedLatch.await(2, TimeUnit.SECONDS), "应异步订阅模型输出流");

        // 模拟客户端断开/超时触发回收
        emitter.complete();
        assertTrue(cancelledLatch.await(2, TimeUnit.SECONDS), "emitter 结束时应及时取消底层 Flux 订阅");
        assertTrue(cancelled.get());
    }
}

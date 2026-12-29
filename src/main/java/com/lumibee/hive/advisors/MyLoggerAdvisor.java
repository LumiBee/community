package com.lumibee.hive.advisors;

import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 脱敏 AI 调用日志 Advisor：仅在 INFO 记录字符长度与耗时，避免用户私有知识库原文落盘。
 */
@Log4j2
public class MyLoggerAdvisor implements CallAdvisor, StreamAdvisor {

    @Override
    public String getName() {
        return this.getClass().getSimpleName();
    }

    @Override
    public int getOrder() {
        return 0;
    }

    private long logRequestMeta(ChatClientRequest request) {
        int promptChars = (request != null && request.prompt() != null && request.prompt().getContents() != null)
                ? request.prompt().getContents().length() : 0;
        log.info("AI Request started: promptChars={}", promptChars);
        return System.currentTimeMillis();
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        long start = logRequestMeta(request);
        ChatClientResponse response = chain.nextCall(request);
        int responseChars = 0;
        if (response != null
                && response.chatResponse() != null
                && response.chatResponse().getResult() != null
                && response.chatResponse().getResult().getOutput() != null
                && response.chatResponse().getResult().getOutput().getText() != null) {
            responseChars = response.chatResponse().getResult().getOutput().getText().length();
        }
        log.info("AI Response finished: responseChars={}, latencyMs={}", responseChars, System.currentTimeMillis() - start);
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        long start = logRequestMeta(request);
        AtomicInteger charCount = new AtomicInteger(0);

        return chain.nextStream(request)
                .doOnNext(resp -> {
                    if (resp != null
                            && resp.chatResponse() != null
                            && resp.chatResponse().getResult() != null
                            && resp.chatResponse().getResult().getOutput() != null) {
                        String text = resp.chatResponse().getResult().getOutput().getText();
                        if (text != null) {
                            charCount.addAndGet(text.length());
                        }
                    }
                })
                .doOnComplete(() -> log.info("AI Stream finished: responseChars={}, latencyMs={}",
                        charCount.get(), System.currentTimeMillis() - start));
    }
}

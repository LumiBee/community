package com.lumibee.hive.advisors;

import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import reactor.core.publisher.Flux;

/**
 * 自定义日志 Advisor
 * 流式调用采用透传方式（doOnNext + doOnComplete），严禁 collectList() 阻塞缓冲，确保首字秒级输出。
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

    private ChatClientRequest before(ChatClientRequest request) {
        log.info("AI Request: {}", request.prompt().getContents());
        return request;
    }

    private void observeAfter(ChatClientResponse advisedResponse) {
        if (advisedResponse != null
                && advisedResponse.chatResponse() != null
                && advisedResponse.chatResponse().getResult() != null
                && advisedResponse.chatResponse().getResult().getOutput() != null) {
            log.info("AI Response: {}", advisedResponse.chatResponse().getResult().getOutput().getText());
        }
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        request = this.before(request);
        ChatClientResponse response = chain.nextCall(request);
        this.observeAfter(response);
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        request = this.before(request);
        StringBuilder buffer = new StringBuilder();

        return chain.nextStream(request)
                .doOnNext(resp -> {
                    if (resp != null
                            && resp.chatResponse() != null
                            && resp.chatResponse().getResult() != null
                            && resp.chatResponse().getResult().getOutput() != null) {
                        String text = resp.chatResponse().getResult().getOutput().getText();
                        if (text != null) {
                            buffer.append(text);
                        }
                    }
                })
                .doOnComplete(() -> log.info("AI Stream Response ({} chars)", buffer.length()));
    }
}

package com.lumibee.hive.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import com.lumibee.hive.advisors.MyLoggerAdvisor;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import lombok.extern.log4j.Log4j2;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
@Log4j2
public class JavaApp {

    private static final int MAX_TRACKED_SESSIONS = 400;

    private final ChatClient chatClient;
    private final PromptTemplate javaPromptTemplate;
    private final MessageWindowChatMemory messageWindowChatMemory;

    // 限制单机内存对话窗口总数，淘汰最久未用会话时同步清理其记忆，防止 OOM
    private final Map<String, Boolean> sessionLru = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    if (size() > MAX_TRACKED_SESSIONS) {
                        messageWindowChatMemory.clear(eldest.getKey());
                        return true;
                    }
                    return false;
                }
            });

    public JavaApp(
            ChatClient.Builder builder,
            @Value("classpath:/prompts/java-guider.st") Resource javaPromptResource) {

        this.javaPromptTemplate = new PromptTemplate(javaPromptResource);

        this.messageWindowChatMemory = MessageWindowChatMemory.builder()
                .maxMessages(40)
                .build();

        this.chatClient = builder
                .defaultAdvisors(
                        MessageChatMemoryAdvisor.builder(messageWindowChatMemory).build(),
                        new MyLoggerAdvisor())
                .build();
    }

    String resolveScopedConversationId(Long userId, String conversationId) {
        String trimmed = (conversationId != null && !conversationId.isBlank()) ? conversationId.trim() : null;
        String scoped;
        if (userId != null) {
            scoped = "user:" + userId + ":" + (trimmed != null ? trimmed : "default");
        } else if (trimmed != null) {
            scoped = "anon:" + trimmed;
        } else {
            scoped = "anon:" + UUID.randomUUID();
        }
        sessionLru.put(scoped, Boolean.TRUE);
        return scoped;
    }

    @Deprecated
    public String doChatWithRag(String message, String conversationId) {
        return doChatSync(message, conversationId, null);
    }

    public String doChatSync(String message, String conversationId, Long userId) {
        String scopedConvId = resolveScopedConversationId(userId, conversationId);
        log.info("JavaApp.doChatSync: message={}, conversationId={}", message, scopedConvId);
        try {
            StringBuilder result = new StringBuilder();
            chatClient.prompt(javaPromptTemplate.create())
                    .user(message)
                    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, scopedConvId))
                    .stream()
                    .content()
                    .doOnNext(result::append)
                    .doOnError(error -> log.error("AI响应错误: {}", error.getMessage(), error))
                    .blockLast(Duration.ofMinutes(5));

            String finalResult = result.toString();
            if (finalResult.isEmpty()) {
                return "抱歉，AI助手暂时无法响应，请稍后再试。";
            }
            return finalResult;
        } catch (Exception e) {
            log.error("Java指导对话失败: {}", e.getMessage(), e);
            return "抱歉，AI助手暂时无法响应，请稍后再试。";
        }
    }

    public Flux<String> doChatWithStream(String message, String conversationId, Long userId) {
        String scopedConvId = resolveScopedConversationId(userId, conversationId);
        log.info("JavaApp.doChatWithStream: message={}, conversationId={}", message, scopedConvId);
        return chatClient.prompt(javaPromptTemplate.create())
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, scopedConvId))
                .stream()
                .content();
    }

    public SseEmitter doChatStream(String message, String conversationId) {
        return doChatStream(message, conversationId, null);
    }

    public SseEmitter doChatStream(String message, String conversationId, Long userId) {
        SseEmitter emitter = new SseEmitter(300000L);

        Disposable subscription = doChatWithStream(message, conversationId, userId)
                .subscribe(
                        content -> {
                            try {
                                emitter.send(content);
                            } catch (Exception e) {
                                emitter.completeWithError(e);
                            }
                        },
                        emitter::completeWithError,
                        emitter::complete);

        emitter.onCompletion(subscription::dispose);
        emitter.onTimeout(() -> {
            subscription.dispose();
            emitter.complete();
        });
        emitter.onError(ex -> subscription.dispose());

        return emitter;
    }
}

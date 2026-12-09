package com.lumibee.hive.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import com.lumibee.hive.advisors.MyLoggerAdvisor;
import com.lumibee.hive.rag.QueryRewriter;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import lombok.extern.log4j.Log4j2;
import reactor.core.publisher.Flux;
import java.time.Duration;

@Component
@Log4j2
public class JavaApp {

    private final ChatClient chatClient;
    private final PromptTemplate javaPromptTemplate;
    private final MessageWindowChatMemory messageWindowChatMemory;
    private final QueryRewriter queryRewriter;

    @jakarta.annotation.Resource
    private ToolCallback[] allTools;

    public JavaApp(ChatClient.Builder builder,
            QueryRewriter queryRewriter,
            @Value("classpath:/prompts/java-guider.st") Resource javaPromptResource) {

        this.javaPromptTemplate = new PromptTemplate(javaPromptResource);
        this.queryRewriter = queryRewriter;

        this.messageWindowChatMemory = MessageWindowChatMemory.builder()
                .maxMessages(40)
                .build();

        this.chatClient = builder
                .defaultAdvisors(
                        MessageChatMemoryAdvisor.builder(messageWindowChatMemory).build(),
                        new MyLoggerAdvisor())
                .build();
    }

    public String doChatWithRag(String message, String conversationId) {
        log.info("JavaApp.doChatWithRag: message={}, conversationId={}", message, conversationId);
        String safeConvId = (conversationId != null && !conversationId.isBlank())
                ? conversationId.trim()
                : ChatMemory.DEFAULT_CONVERSATION_ID;
        try {
            StringBuilder result = new StringBuilder();
            chatClient.prompt(javaPromptTemplate.create())
                    .user(message)
                    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, safeConvId))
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

    public Flux<String> doChatWithStream(String message, String conversationId) {
        log.info("JavaApp.doChatWithStream: message={}, conversationId={}", message, conversationId);
        String safeConvId = (conversationId != null && !conversationId.isBlank())
                ? conversationId.trim()
                : ChatMemory.DEFAULT_CONVERSATION_ID;
        return chatClient.prompt(javaPromptTemplate.create())
                .user(message)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, safeConvId))
                .stream()
                .content();
    }

    public SseEmitter doChatStream(String message, String conversationId) {
        SseEmitter emitter = new SseEmitter(300000L);

        doChatWithStream(message, conversationId)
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

        return emitter;
    }
}
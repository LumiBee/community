package com.lumibee.hive.config;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * 注册支持自动回退的主 {@link ChatModel} Bean，统一接管所有基于 Spring AI ChatModel / ChatClient 的对话调用。
 */
@Configuration
@EnableConfigurationProperties(ChatModelFallbackProperties.class)
public class ChatModelFallbackConfig {

    @Bean
    @Primary
    @ConditionalOnProperty(prefix = "ai.chat.fallback", name = "enabled", havingValue = "true", matchIfMissing = true)
    public ChatModel fallbackChatModel(
            OpenAiChatModel openAiChatModel,
            ChatModelFallbackProperties properties) {
        return new FallbackChatModel(openAiChatModel, properties);
    }
}

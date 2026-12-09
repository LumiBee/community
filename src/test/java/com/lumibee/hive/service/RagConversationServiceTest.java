package com.lumibee.hive.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.mapper.RagConversationMessageMapper;
import com.lumibee.hive.model.RagConversationMessage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagConversationServiceTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    private ObjectMapper createMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        return mapper;
    }

    @Test
    @SuppressWarnings("unchecked")
    void appendTurnWritesToRedisAndMysqlAndReadsFromRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get("hive:rag:conv:turns:10:conv-1")).thenReturn(null);

        RagConversationMessageMapper mapper = mock(RagConversationMessageMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of());

        RagConversationService service = new RagConversationService(
                providerOf(redis), providerOf(mapper), createMapper());

        List<RagCitationDTO> citations = List.of(RagCitationDTO.builder()
                .index(1)
                .sourceName("Redis指南.md")
                .docType("article")
                .articleId(88)
                .build());

        service.appendTurn(10L, "conv-1", "rag", "什么是缓存穿透？", "可以使用布隆过滤器防护 [1]。",
                "Redis 缓存穿透防护", citations);

        verify(valueOps).set(eq("hive:rag:conv:turns:10:conv-1"), any(), any(Duration.class));
        verify(mapper, times(2)).insert(any(RagConversationMessage.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void getRecentTurnsFallsBackToDatabaseAndWarmsRedisCache() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get("hive:rag:conv:turns:10:conv-2")).thenReturn(null);

        RagConversationMessage m1 = new RagConversationMessage();
        m1.setId(2L);
        m1.setRole("assistant");
        m1.setContent("通过 Redisson 锁续期实现。");
        m1.setGmtCreate(LocalDateTime.now());

        RagConversationMessage m0 = new RagConversationMessage();
        m0.setId(1L);
        m0.setRole("user");
        m0.setContent("分布式锁怎么续期？");
        m0.setGmtCreate(LocalDateTime.now());

        RagConversationMessageMapper mapper = mock(RagConversationMessageMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of(m1, m0)); // desc order

        RagConversationService service = new RagConversationService(
                providerOf(redis), providerOf(mapper), createMapper());

        List<RagConversationService.ChatTurn> turns = service.getRecentTurns("10:conv-2", 4);
        assertEquals(1, turns.size());
        assertEquals("分布式锁怎么续期？", turns.get(0).getUserQuestion());
        assertEquals("通过 Redisson 锁续期实现。", turns.get(0).getAssistantAnswer());
        verify(valueOps).set(eq("hive:rag:conv:turns:10:conv-2"), any(), any(Duration.class));
    }

    @Test
    void fallsBackToLocalMemoryWhenRedisAndDbAreUnavailable() {
        RagConversationService service = new RagConversationService(
                providerOf(null), providerOf(null), createMapper());

        service.appendTurn(99L, "local-1", "rag", "问题1", "回答1", null, List.of());
        List<RagConversationService.ChatTurn> turns = service.getRecentTurns("99:local-1", 4);

        assertEquals(1, turns.size());
        assertEquals("问题1", turns.get(0).getUserQuestion());
        assertTrue(service.deleteConversation(99L, "local-1"));
        assertTrue(service.getRecentTurns("99:local-1", 4).isEmpty());
    }
}

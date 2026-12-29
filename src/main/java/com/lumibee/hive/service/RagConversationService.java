package com.lumibee.hive.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.mapper.RagConversationMessageMapper;
import com.lumibee.hive.model.RagConversationMessage;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 多轮会话持久化服务：
 * 1. 热路径使用 Redis 滑动窗口缓存最近对话轮次（7天TTL，支持多实例共享）
 * 2. 持久化写入 MySQL rag_conversation_messages，支持页面刷新恢复与引用溯源回放
 * 3. 在 Redis/MySQL 均不可用的测试或降级模式下自动回退至进程内有界 LRU 缓存
 */
@Service
@Log4j2
public class RagConversationService {

    private static final String REDIS_KEY_PREFIX = "hive:rag:conv:turns:";
    private static final Duration REDIS_TTL = Duration.ofDays(7);
    private static final int MAX_LOCAL_SESSIONS = 400;
    private static final int MAX_CACHED_TURNS = 10;

    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final ObjectProvider<RagConversationMessageMapper> messageMapperProvider;
    private final ObjectProvider<PlatformTransactionManager> transactionManagerProvider;
    private final ObjectMapper objectMapper;

    private final Map<String, Deque<ChatTurn>> localFallbackStore = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Deque<ChatTurn>> eldest) {
                    return size() > MAX_LOCAL_SESSIONS;
                }
            });

    public RagConversationService(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<RagConversationMessageMapper> messageMapperProvider,
            ObjectMapper objectMapper) {
        this(redisTemplateProvider, messageMapperProvider, null, objectMapper);
    }

    @Autowired
    public RagConversationService(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<RagConversationMessageMapper> messageMapperProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            ObjectMapper objectMapper) {
        this.redisTemplateProvider = redisTemplateProvider;
        this.messageMapperProvider = messageMapperProvider;
        this.transactionManagerProvider = transactionManagerProvider;
        this.objectMapper = objectMapper;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChatTurn {
        private String userQuestion;
        private String assistantAnswer;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConversationSummaryDTO {
        private String conversationId;
        private String title;
        private int messageCount;
        private LocalDateTime lastActiveAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PersistedMessageDTO {
        private Long id;
        private String role;
        private String content;
        private String rewrittenQuery;
        private List<RagCitationDTO> citations;
        private LocalDateTime gmtCreate;
    }

    public String buildSessionKey(Long userId, String conversationId) {
        return buildSessionKey(userId, conversationId, null);
    }

    public String buildSessionKey(Long userId, String conversationId, String assistantType) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        String typePrefix = (assistantType != null && !assistantType.isBlank()
                && !"rag".equalsIgnoreCase(assistantType.trim()))
                ? assistantType.trim().toLowerCase() + ":"
                : "";
        return (userId != null ? userId : "anon") + ":" + typePrefix + conversationId.trim();
    }

    public List<ChatTurn> getRecentTurns(String sessionKey, int maxTurns) {
        if (sessionKey == null || maxTurns <= 0) {
            return List.of();
        }

        List<ChatTurn> cached = readFromRedis(sessionKey);
        if (cached != null) {
            return tail(cached, maxTurns);
        }

        List<ChatTurn> fromDb = readTurnsFromDatabase(sessionKey, maxTurns);
        if (!fromDb.isEmpty()) {
            writeToRedis(sessionKey, fromDb);
            return fromDb;
        }

        synchronized (localFallbackStore) {
            Deque<ChatTurn> deque = localFallbackStore.get(sessionKey);
            return deque == null ? List.of() : tail(new ArrayList<>(deque), maxTurns);
        }
    }

    public void appendTurn(
            Long userId,
            String conversationId,
            String assistantType,
            String question,
            String answer,
            String rewrittenQuery,
            List<RagCitationDTO> citations) {
        String sessionKey = buildSessionKey(userId, conversationId, assistantType);
        if (sessionKey == null || question == null || answer == null || answer.isBlank()) {
            return;
        }

        List<ChatTurn> turns = new ArrayList<>(getRecentTurns(sessionKey, MAX_CACHED_TURNS));
        turns.add(new ChatTurn(question, answer));
        while (turns.size() > MAX_CACHED_TURNS) {
            turns.remove(0);
        }

        writeToRedis(sessionKey, turns);
        synchronized (localFallbackStore) {
            Deque<ChatTurn> deque = localFallbackStore.computeIfAbsent(sessionKey, k -> new ArrayDeque<>());
            deque.clear();
            deque.addAll(turns);
        }

        persistTurnToDatabase(sessionKey, userId, conversationId.trim(), assistantType, question, answer, rewrittenQuery, citations);
    }

    public List<ConversationSummaryDTO> listUserConversations(Long userId, String assistantType, int limit) {
        if (userId == null) {
            return List.of();
        }
        RagConversationMessageMapper mapper = messageMapperProvider != null
                ? messageMapperProvider.getIfAvailable()
                : null;
        if (mapper == null) {
            return List.of();
        }

        String safeType = (assistantType == null || assistantType.isBlank()) ? "rag" : assistantType.trim();
        int maxRows = Math.max(20, Math.min(300, limit * 12));
        List<RagConversationMessage> rows = mapper.selectList(
                new LambdaQueryWrapper<RagConversationMessage>()
                        .eq(RagConversationMessage::getUserId, userId)
                        .eq(RagConversationMessage::getAssistantType, safeType)
                        .orderByDesc(RagConversationMessage::getId)
                        .last("LIMIT " + maxRows));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }

        Map<String, ConversationSummaryDTO> grouped = new LinkedHashMap<>();
        List<RagConversationMessage> ascending = new ArrayList<>(rows);
        Collections.reverse(ascending);

        for (RagConversationMessage msg : ascending) {
            ConversationSummaryDTO summary = grouped.get(msg.getConversationId());
            if (summary == null) {
                String title = "user".equals(msg.getRole())
                        ? truncateTitle(msg.getContent())
                        : "新会话";
                summary = ConversationSummaryDTO.builder()
                        .conversationId(msg.getConversationId())
                        .title(title)
                        .messageCount(1)
                        .lastActiveAt(msg.getGmtCreate())
                        .build();
                grouped.put(msg.getConversationId(), summary);
            } else {
                if ("新会话".equals(summary.getTitle()) && "user".equals(msg.getRole())) {
                    summary.setTitle(truncateTitle(msg.getContent()));
                }
                summary.setMessageCount(summary.getMessageCount() + 1);
                summary.setLastActiveAt(msg.getGmtCreate());
            }
        }

        List<ConversationSummaryDTO> result = new ArrayList<>(grouped.values());
        result.sort((a, b) -> {
            LocalDateTime t1 = a.getLastActiveAt();
            LocalDateTime t2 = b.getLastActiveAt();
            if (t1 == null && t2 == null) return 0;
            if (t1 == null) return 1;
            if (t2 == null) return -1;
            return t2.compareTo(t1);
        });
        return result.size() > limit ? result.subList(0, limit) : result;
    }

    public List<PersistedMessageDTO> getConversationMessages(Long userId, String conversationId) {
        return getConversationMessages(userId, conversationId, null);
    }

    public List<PersistedMessageDTO> getConversationMessages(Long userId, String conversationId, String assistantType) {
        if (userId == null || conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        RagConversationMessageMapper mapper = messageMapperProvider != null
                ? messageMapperProvider.getIfAvailable()
                : null;
        if (mapper == null) {
            return List.of();
        }

        String sessionKey = buildSessionKey(userId, conversationId, assistantType);
        LambdaQueryWrapper<RagConversationMessage> wrapper = new LambdaQueryWrapper<RagConversationMessage>()
                .eq(RagConversationMessage::getSessionKey, sessionKey)
                .eq(RagConversationMessage::getUserId, userId);
        if (assistantType != null && !assistantType.isBlank()) {
            wrapper.eq(RagConversationMessage::getAssistantType, assistantType.trim());
        }
        List<RagConversationMessage> rows = mapper.selectList(wrapper.orderByAsc(RagConversationMessage::getId));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }

        List<PersistedMessageDTO> dtos = new ArrayList<>(rows.size());
        for (RagConversationMessage row : rows) {
            dtos.add(PersistedMessageDTO.builder()
                    .id(row.getId())
                    .role(row.getRole())
                    .content(row.getContent())
                    .rewrittenQuery(row.getRewrittenQuery())
                    .citations(parseCitations(row.getCitationsJson()))
                    .gmtCreate(row.getGmtCreate())
                    .build());
        }
        return dtos;
    }

    public boolean deleteConversation(Long userId, String conversationId) {
        return deleteConversation(userId, conversationId, null);
    }

    public boolean deleteConversation(Long userId, String conversationId, String assistantType) {
        if (userId == null || conversationId == null || conversationId.isBlank()) {
            return false;
        }
        String sessionKey = buildSessionKey(userId, conversationId, assistantType);
        deleteFromRedis(sessionKey);
        synchronized (localFallbackStore) {
            localFallbackStore.remove(sessionKey);
        }

        RagConversationMessageMapper mapper = messageMapperProvider != null
                ? messageMapperProvider.getIfAvailable()
                : null;
        if (mapper == null) {
            return true;
        }
        LambdaQueryWrapper<RagConversationMessage> wrapper = new LambdaQueryWrapper<RagConversationMessage>()
                .eq(RagConversationMessage::getSessionKey, sessionKey)
                .eq(RagConversationMessage::getUserId, userId);
        if (assistantType != null && !assistantType.isBlank()) {
            wrapper.eq(RagConversationMessage::getAssistantType, assistantType.trim());
        }
        int deleted = mapper.delete(wrapper);
        return deleted > 0;
    }

    private List<ChatTurn> readFromRedis(String sessionKey) {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null) {
            return null;
        }
        try {
            String json = redis.opsForValue().get(REDIS_KEY_PREFIX + sessionKey);
            if (json == null || json.isBlank()) {
                return null;
            }
            return objectMapper.readValue(json, new TypeReference<List<ChatTurn>>() {});
        } catch (Exception e) {
            log.debug("读取 RAG 会话 Redis 缓存跳过: {}", e.getMessage());
            return null;
        }
    }

    private void writeToRedis(String sessionKey, List<ChatTurn> turns) {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(turns);
            redis.opsForValue().set(REDIS_KEY_PREFIX + sessionKey, json, REDIS_TTL);
        } catch (Exception e) {
            log.debug("写入 RAG 会话 Redis 缓存跳过: {}", e.getMessage());
        }
    }

    private void deleteFromRedis(String sessionKey) {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null) {
            return;
        }
        try {
            redis.delete(REDIS_KEY_PREFIX + sessionKey);
        } catch (Exception e) {
            log.debug("删除 RAG 会话 Redis 缓存跳过: {}", e.getMessage());
        }
    }

    private List<ChatTurn> readTurnsFromDatabase(String sessionKey, int maxTurns) {
        RagConversationMessageMapper mapper = messageMapperProvider != null
                ? messageMapperProvider.getIfAvailable()
                : null;
        if (mapper == null) {
            return List.of();
        }
        try {
            List<RagConversationMessage> rows = mapper.selectList(
                    new LambdaQueryWrapper<RagConversationMessage>()
                            .eq(RagConversationMessage::getSessionKey, sessionKey)
                            .orderByDesc(RagConversationMessage::getId)
                            .last("LIMIT " + (maxTurns * 2)));
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<RagConversationMessage> ascending = new ArrayList<>(rows);
            Collections.reverse(ascending);
            List<ChatTurn> turns = new ArrayList<>();
            String pendingQuestion = null;
            for (RagConversationMessage row : ascending) {
                if ("user".equals(row.getRole())) {
                    pendingQuestion = row.getContent();
                } else if ("assistant".equals(row.getRole()) && pendingQuestion != null) {
                    turns.add(new ChatTurn(pendingQuestion, row.getContent()));
                    pendingQuestion = null;
                }
            }
            return tail(turns, maxTurns);
        } catch (Exception e) {
            log.debug("读取 RAG 会话数据库历史跳过: {}", e.getMessage());
            return List.of();
        }
    }

    private void persistTurnToDatabase(
            String sessionKey,
            Long userId,
            String conversationId,
            String assistantType,
            String question,
            String answer,
            String rewrittenQuery,
            List<RagCitationDTO> citations) {
        RagConversationMessageMapper mapper = messageMapperProvider != null
                ? messageMapperProvider.getIfAvailable()
                : null;
        if (mapper == null || userId == null) {
            return;
        }
        try {
            String safeType = (assistantType == null || assistantType.isBlank()) ? "rag" : assistantType.trim();
            LocalDateTime now = LocalDateTime.now();

            RagConversationMessage userMsg = new RagConversationMessage();
            userMsg.setSessionKey(sessionKey);
            userMsg.setUserId(userId);
            userMsg.setConversationId(conversationId);
            userMsg.setAssistantType(safeType);
            userMsg.setRole("user");
            userMsg.setContent(question);
            userMsg.setGmtCreate(now);
            RagConversationMessage assistantMsg = new RagConversationMessage();
            assistantMsg.setSessionKey(sessionKey);
            assistantMsg.setUserId(userId);
            assistantMsg.setConversationId(conversationId);
            assistantMsg.setAssistantType(safeType);
            assistantMsg.setRole("assistant");
            assistantMsg.setContent(answer);
            assistantMsg.setRewrittenQuery(
                    rewrittenQuery != null && rewrittenQuery.length() > 512
                            ? rewrittenQuery.substring(0, 512)
                            : rewrittenQuery);
            assistantMsg.setCitationsJson(serializeCitations(citations));
            assistantMsg.setGmtCreate(now);

            Runnable writeAction = () -> {
                mapper.insert(userMsg);
                mapper.insert(assistantMsg);
            };
            PlatformTransactionManager txManager = transactionManagerProvider != null
                    ? transactionManagerProvider.getIfAvailable()
                    : null;
            if (txManager != null) {
                new TransactionTemplate(txManager).executeWithoutResult(status -> writeAction.run());
            } else {
                writeAction.run();
            }
        } catch (Exception e) {
            log.warn("持久化 RAG 会话消息失败（已降级仅缓存）: {}", e.getMessage());
        }
    }

    private String serializeCitations(List<RagCitationDTO> citations) {
        if (citations == null || citations.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(citations);
        } catch (Exception e) {
            return null;
        }
    }

    private List<RagCitationDTO> parseCitations(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<RagCitationDTO>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<ChatTurn> tail(List<ChatTurn> list, int limit) {
        if (list.size() <= limit) {
            return list;
        }
        return new ArrayList<>(list.subList(list.size() - limit, list.size()));
    }

    private String truncateTitle(String text) {
        if (text == null || text.isBlank()) {
            return "新会话";
        }
        String normalized = text.replaceAll("\\s+", " ").trim();
        return normalized.length() > 36 ? normalized.substring(0, 36) + "..." : normalized;
    }
}

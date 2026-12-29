package com.lumibee.hive.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.mapper.SyncOutboxMapper;
import com.lumibee.hive.model.SyncOutbox;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@Log4j2
public class SyncOutboxService {

    public static final String AGG_ARTICLE = "ARTICLE";
    public static final String CHANNEL_ES_FULLTEXT = "ES_FULLTEXT";
    public static final String CHANNEL_RAG_PIPELINE = "RAG_PIPELINE";
    public static final String CHANNEL_DELETE_CHUNKS = "DELETE_CHUNKS";
    public static final String EVENT_UPSERT = "UPSERT";
    public static final String EVENT_DELETE = "DELETE";

    @Autowired(required = false)
    private SyncOutboxMapper syncOutboxMapper;

    @Autowired(required = false)
    private ApplicationEventPublisher eventPublisher;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public void enqueueArticleSync(Long userId, int articleId, long entityVersion, boolean deleteEvent) {
        String eventType = deleteEvent ? EVENT_DELETE : EVENT_UPSERT;
        enqueue(AGG_ARTICLE, (long) articleId, userId, CHANNEL_ES_FULLTEXT, eventType, entityVersion, null);
        enqueue(AGG_ARTICLE, (long) articleId, userId, CHANNEL_RAG_PIPELINE, eventType, entityVersion, null);
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new OutboxWakeupEvent(articleId, entityVersion));
        }
    }

    public void enqueueChunkDeletion(Long userId, List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return;
        }
        try {
            String payload = objectMapper.writeValueAsString(Map.of("chunkIds", chunkIds));
            enqueue("KNOWLEDGE_DOC", 0L, userId != null ? userId : 0L,
                    CHANNEL_DELETE_CHUNKS, EVENT_DELETE, System.currentTimeMillis(), payload);
        } catch (Exception e) {
            log.warn("序列化孤儿切片清理 Outbox 失败: {}", e.getMessage());
        }
    }

    private void enqueue(
            String aggregateType,
            Long aggregateId,
            Long userId,
            String targetChannel,
            String eventType,
            long entityVersion,
            String payload) {
        if (syncOutboxMapper == null) {
            return;
        }
        SyncOutbox row = SyncOutbox.builder()
                .eventId(UUID.randomUUID().toString())
                .aggregateType(aggregateType)
                .aggregateId(aggregateId)
                .userId(userId != null ? userId : 0L)
                .targetChannel(targetChannel)
                .eventType(eventType)
                .entityVersion(entityVersion)
                .payload(payload)
                .status("PENDING")
                .retryCount(0)
                .maxRetries(6)
                .nextRetryAt(LocalDateTime.now())
                .gmtCreate(LocalDateTime.now())
                .gmtModified(LocalDateTime.now())
                .build();
        syncOutboxMapper.insert(row);
    }

    public record OutboxWakeupEvent(int articleId, long entityVersion) {}
}

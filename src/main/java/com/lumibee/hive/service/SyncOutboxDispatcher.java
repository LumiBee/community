package com.lumibee.hive.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.SyncOutboxMapper;
import com.lumibee.hive.mapper.UserMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.ArticleDocument;
import com.lumibee.hive.model.SyncOutbox;
import com.lumibee.hive.model.User;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 事务性本地消息表派发器：支持提交后唤醒、SKIP LOCKED 抢占、低版本折叠、单调版本闸门、指数退避与死信重放。
 */
@Service
@Log4j2
public class SyncOutboxDispatcher {

    private static final int BATCH_SIZE = 20;
    private static final int STALE_LOCK_MINUTES = 3;

    private final String instanceId = UUID.randomUUID().toString();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired(required = false)
    private SyncOutboxMapper syncOutboxMapper;

    @Autowired(required = false)
    private ArticleMapper articleMapper;

    @Autowired(required = false)
    private UserMapper userMapper;

    @Autowired(required = false)
    private ArticleRepository articleRepository;

    @Autowired(required = false)
    private KnowledgeBaseService knowledgeBaseService;

    @Autowired(required = false)
    private ObjectProvider<VectorStore> vectorStoreProvider;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onWakeup(SyncOutboxService.OutboxWakeupEvent event) {
        try {
            dispatchPendingBatch();
        } catch (Exception e) {
            log.debug("Outbox 即时唤醒派发延迟至定时任务: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 2000)
    public void scheduledDispatch() {
        if (syncOutboxMapper == null) {
            return;
        }
        try {
            dispatchPendingBatch();
        } catch (Exception e) {
            log.debug("Outbox 定时派发跳过: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 60000)
    public void reclaimStaleLocks() {
        if (syncOutboxMapper == null) {
            return;
        }
        try {
            int reclaimed = syncOutboxMapper.reclaimStaleLocks(STALE_LOCK_MINUTES);
            if (reclaimed > 0) {
                log.warn("回收僵死 Outbox 任务 {} 条", reclaimed);
            }
        } catch (Exception e) {
            log.debug("回收僵死 Outbox 任务跳过: {}", e.getMessage());
        }
    }

    public int dispatchPendingBatch() {
        if (syncOutboxMapper == null) {
            return 0;
        }
        List<SyncOutbox> claimed = claimBatch();
        for (SyncOutbox event : claimed) {
            processEvent(event);
        }
        return claimed.size();
    }

    @Transactional
    protected List<SyncOutbox> claimBatch() {
        List<SyncOutbox> pending = syncOutboxMapper.selectPendingForUpdate(BATCH_SIZE);
        LocalDateTime now = LocalDateTime.now();
        for (SyncOutbox event : pending) {
            event.setStatus("PROCESSING");
            event.setLockedBy(instanceId);
            event.setLockedAt(now);
            syncOutboxMapper.updateById(event);
        }
        return pending;
    }

    public void processEvent(SyncOutbox event) {
        try {
            Long latestVersion = syncOutboxMapper.findLatestVersion(
                    event.getAggregateType(), event.getAggregateId(), event.getTargetChannel());
            if (latestVersion != null && event.getEntityVersion() != null && latestVersion > event.getEntityVersion()) {
                markDone(event);
                return;
            }

            switch (event.getTargetChannel()) {
                case SyncOutboxService.CHANNEL_ES_FULLTEXT -> handleEsFulltext(event);
                case SyncOutboxService.CHANNEL_RAG_PIPELINE -> handleRagPipeline(event);
                case SyncOutboxService.CHANNEL_DELETE_CHUNKS -> handleDeleteChunks(event);
                default -> log.warn("未知 Outbox 通道: {}", event.getTargetChannel());
            }
            markDone(event);
        } catch (Exception ex) {
            markRetryOrDead(event, ex);
        }
    }

    private void handleEsFulltext(SyncOutbox event) {
        if (articleRepository == null || articleMapper == null) {
            return;
        }
        int articleId = event.getAggregateId().intValue();
        if (SyncOutboxService.EVENT_DELETE.equals(event.getEventType())) {
            Article latest = articleMapper.selectById(articleId);
            if (latest != null && isActivePublished(latest) && isNewerThan(latest, event.getEntityVersion())) {
                return;
            }
            articleRepository.deleteById(articleId);
            return;
        }

        Article latest = articleMapper.selectById(articleId);
        if (latest == null || !isActivePublished(latest)) {
            articleRepository.deleteById(articleId);
            return;
        }
        if (isNewerThan(latest, event.getEntityVersion())) {
            return;
        }
        User user = userMapper != null ? userMapper.selectById(latest.getUserId()) : null;
        ArticleDocument doc = new ArticleDocument();
        doc.setId(latest.getArticleId());
        doc.setTitle(latest.getTitle());
        doc.setContent(latest.getContent());
        doc.setExcerpt(latest.getExcerpt());
        doc.setSlug(latest.getSlug());
        doc.setLikes(latest.getLikes());
        doc.setViewCount(latest.getViewCount());
        doc.setUserId(latest.getUserId());
        doc.setUserName(user != null ? user.getName() : "");
        doc.setAvatarUrl(user != null ? user.getAvatarUrl() : "");
        doc.setBackgroundUrl(latest.getBackgroundUrl());
        doc.setGmtModified(latest.getGmtModified() != null ? latest.getGmtModified().toString() : null);
        doc.setStatus("published");
        articleRepository.save(doc);
    }

    private void handleRagPipeline(SyncOutbox event) {
        if (knowledgeBaseService == null || articleMapper == null) {
            return;
        }
        int articleId = event.getAggregateId().intValue();
        if (SyncOutboxService.EVENT_DELETE.equals(event.getEventType())) {
            Article latest = articleMapper.selectById(articleId);
            if (latest != null && isActivePublished(latest) && isNewerThan(latest, event.getEntityVersion())) {
                return;
            }
            knowledgeBaseService.deleteArticleFromKnowledgeBase(event.getUserId(), articleId);
            return;
        }

        Article latest = articleMapper.selectById(articleId);
        if (latest == null || !isActivePublished(latest)) {
            knowledgeBaseService.deleteArticleFromKnowledgeBase(event.getUserId(), articleId);
            return;
        }
        if (isNewerThan(latest, event.getEntityVersion())) {
            return;
        }
        knowledgeBaseService.syncSingleArticle(
                latest.getUserId(), latest.getArticleId(), latest.getTitle(), latest.getContent());
    }

    private void handleDeleteChunks(SyncOutbox event) throws Exception {
        VectorStore vectorStore = vectorStoreProvider != null ? vectorStoreProvider.getIfAvailable() : null;
        if (vectorStore == null || event.getPayload() == null) {
            return;
        }
        Map<String, List<String>> map = objectMapper.readValue(event.getPayload(), new TypeReference<>() {});
        List<String> chunkIds = map.get("chunkIds");
        if (chunkIds != null && !chunkIds.isEmpty()) {
            vectorStore.delete(chunkIds);
        }
    }

    private boolean isActivePublished(Article article) {
        return article.getStatus() == Article.ArticleStatus.published
                && (article.getDeleted() == null || article.getDeleted() == 0);
    }

    private boolean isNewerThan(Article article, Long eventVersion) {
        return article.getSyncVersion() != null && eventVersion != null && article.getSyncVersion() > eventVersion;
    }

    private void markDone(SyncOutbox event) {
        event.setStatus("DONE");
        event.setLockedBy(null);
        event.setLockedAt(null);
        event.setLastError(null);
        syncOutboxMapper.updateById(event);
    }

    private void markRetryOrDead(SyncOutbox event, Exception ex) {
        int nextRetry = (event.getRetryCount() != null ? event.getRetryCount() : 0) + 1;
        int maxRetries = event.getMaxRetries() != null ? event.getMaxRetries() : 6;
        String errMsg = ex.getMessage();
        if (errMsg != null && errMsg.length() > 1000) {
            errMsg = errMsg.substring(0, 1000);
        }
        event.setRetryCount(nextRetry);
        event.setLastError(errMsg);
        event.setLockedBy(null);
        event.setLockedAt(null);
        if (nextRetry >= maxRetries) {
            event.setStatus("DEAD");
            if (meterRegistry != null) {
                meterRegistry.counter("hive.outbox.dead.total", "channel", event.getTargetChannel()).increment();
            }
            log.error("Outbox 事件进入死信: id={}, channel={}, aggregateId={}, err={}",
                    event.getId(), event.getTargetChannel(), event.getAggregateId(), errMsg);
        } else {
            long delaySec = Math.min(3600L, 5L * (1L << Math.min(nextRetry, 10)));
            event.setStatus("PENDING");
            event.setNextRetryAt(LocalDateTime.now().plusSeconds(delaySec));
        }
        syncOutboxMapper.updateById(event);
    }

    public List<SyncOutbox> listDeadEvents(int limit) {
        if (syncOutboxMapper == null) {
            return List.of();
        }
        return syncOutboxMapper.selectDeadEvents(Math.min(Math.max(1, limit), 100));
    }

    public boolean replayEvent(long id) {
        if (syncOutboxMapper == null) {
            return false;
        }
        SyncOutbox event = syncOutboxMapper.selectById(id);
        if (event == null) {
            return false;
        }
        event.setStatus("PENDING");
        event.setRetryCount(0);
        event.setNextRetryAt(LocalDateTime.now());
        event.setLockedBy(null);
        event.setLockedAt(null);
        syncOutboxMapper.updateById(event);
        return true;
    }
}

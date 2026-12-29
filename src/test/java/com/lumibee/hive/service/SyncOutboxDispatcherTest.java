package com.lumibee.hive.service;

import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.SyncOutboxMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.SyncOutbox;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SyncOutboxDispatcherTest {

    @Test
    void skipsStaleVersionWhenNewerOutboxEventExists() {
        SyncOutboxDispatcher dispatcher = new SyncOutboxDispatcher();
        SyncOutboxMapper outboxMapper = mock(SyncOutboxMapper.class);
        ArticleRepository repo = mock(ArticleRepository.class);
        ArticleMapper articleMapper = mock(ArticleMapper.class);
        ReflectionTestUtils.setField(dispatcher, "syncOutboxMapper", outboxMapper);
        ReflectionTestUtils.setField(dispatcher, "articleRepository", repo);
        ReflectionTestUtils.setField(dispatcher, "articleMapper", articleMapper);

        SyncOutbox stale = new SyncOutbox();
        stale.setId(1L);
        stale.setAggregateType("ARTICLE");
        stale.setAggregateId(10L);
        stale.setTargetChannel(SyncOutboxService.CHANNEL_ES_FULLTEXT);
        stale.setEventType(SyncOutboxService.EVENT_UPSERT);
        stale.setEntityVersion(2L);
        stale.setStatus("PROCESSING");

        when(outboxMapper.findLatestVersion("ARTICLE", 10L, SyncOutboxService.CHANNEL_ES_FULLTEXT))
                .thenReturn(5L);

        dispatcher.processEvent(stale);

        assertEquals("DONE", stale.getStatus());
        verify(repo, never()).save(org.mockito.ArgumentMatchers.any());
        verify(outboxMapper).updateById(stale);
    }

    @Test
    void replaysDeadLetterEventBackToPending() {
        SyncOutboxDispatcher dispatcher = new SyncOutboxDispatcher();
        SyncOutboxMapper outboxMapper = mock(SyncOutboxMapper.class);
        ReflectionTestUtils.setField(dispatcher, "syncOutboxMapper", outboxMapper);

        SyncOutbox dead = new SyncOutbox();
        dead.setId(7L);
        dead.setStatus("DEAD");
        dead.setRetryCount(6);
        dead.setLockedBy("node-1");
        when(outboxMapper.selectById(7L)).thenReturn(dead);

        assertTrue(dispatcher.replayEvent(7L));
        assertEquals("PENDING", dead.getStatus());
        assertEquals(0, dead.getRetryCount());
        assertNull(dead.getLockedBy());
        verify(outboxMapper).updateById(dead);
    }

    @Test
    void movesEventToDeadLetterAfterMaxRetries() {
        SyncOutboxDispatcher dispatcher = new SyncOutboxDispatcher();
        SyncOutboxMapper outboxMapper = mock(SyncOutboxMapper.class);
        ArticleRepository repo = mock(ArticleRepository.class);
        ArticleMapper articleMapper = mock(ArticleMapper.class);
        ReflectionTestUtils.setField(dispatcher, "syncOutboxMapper", outboxMapper);
        ReflectionTestUtils.setField(dispatcher, "articleRepository", repo);
        ReflectionTestUtils.setField(dispatcher, "articleMapper", articleMapper);

        SyncOutbox event = new SyncOutbox();
        event.setId(9L);
        event.setAggregateType("ARTICLE");
        event.setAggregateId(20L);
        event.setTargetChannel(SyncOutboxService.CHANNEL_ES_FULLTEXT);
        event.setEventType(SyncOutboxService.EVENT_UPSERT);
        event.setEntityVersion(1L);
        event.setRetryCount(5);
        event.setMaxRetries(6);
        event.setStatus("PROCESSING");

        Article article = new Article();
        article.setArticleId(20);
        article.setStatus(Article.ArticleStatus.published);
        article.setDeleted(0);
        article.setSyncVersion(1L);

        when(outboxMapper.findLatestVersion("ARTICLE", 20L, SyncOutboxService.CHANNEL_ES_FULLTEXT)).thenReturn(1L);
        when(articleMapper.selectById(20)).thenReturn(article);
        when(repo.save(org.mockito.ArgumentMatchers.any())).thenThrow(new RuntimeException("ES unavailable"));

        dispatcher.processEvent(event);

        assertEquals("DEAD", event.getStatus());
        assertEquals(6, event.getRetryCount());
        verify(outboxMapper).updateById(event);
    }
}

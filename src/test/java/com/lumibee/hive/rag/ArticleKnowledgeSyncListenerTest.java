package com.lumibee.hive.rag;

import com.lumibee.hive.service.KnowledgeBaseService;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ArticleKnowledgeSyncListenerTest {

    @Test
    void onArticleDeletedDelegatesAndHandlesErrorsGracefully() {
        KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
        ArticleKnowledgeSyncListener listener = new ArticleKnowledgeSyncListener(kbService);

        listener.onArticleDeleted(new ArticleKnowledgeSyncListener.ArticleDeleteEvent(7L, 55));
        verify(kbService).deleteArticleFromKnowledgeBase(7L, 55);

        doThrow(new RuntimeException("ES unavailable")).when(kbService).deleteArticleFromKnowledgeBase(7L, 56);
        listener.onArticleDeleted(new ArticleKnowledgeSyncListener.ArticleDeleteEvent(7L, 56));
    }
}

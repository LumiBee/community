package com.lumibee.hive.rag;

import com.lumibee.hive.service.KnowledgeBaseService;
import lombok.extern.log4j.Log4j2;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 监听文章发布与更新事务提交事件，异步将最新文章切片写入个人 RAG 知识库。
 */
@Component
@Log4j2
public class ArticleKnowledgeSyncListener {

    public record ArticleSyncEvent(Long userId, Integer articleId, String title, String content) {
    }

    public record ArticleDeleteEvent(Long userId, Integer articleId) {
    }

    private final KnowledgeBaseService knowledgeBaseService;

    public ArticleKnowledgeSyncListener(KnowledgeBaseService knowledgeBaseService) {
        this.knowledgeBaseService = knowledgeBaseService;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onArticlePublished(ArticleSyncEvent event) {
        if (event == null || event.userId() == null || event.content() == null || event.content().isBlank()) {
            return;
        }
        try {
            knowledgeBaseService.syncSingleArticle(
                    event.userId(),
                    event.articleId(),
                    event.title(),
                    event.content());
            log.info("文章已异步同步到个人 RAG 知识库: userId={}, articleId={}", event.userId(), event.articleId());
        } catch (Exception e) {
            log.warn("文章异步同步 RAG 知识库跳过: articleId={}, reason={}", event.articleId(), e.getMessage());
        }
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onArticleDeleted(ArticleDeleteEvent event) {
        if (event == null || event.userId() == null || event.articleId() == null) {
            return;
        }
        try {
            boolean removed = knowledgeBaseService.deleteArticleFromKnowledgeBase(event.userId(), event.articleId());
            if (removed) {
                log.info("已同步清理被删除文章的个人 RAG 知识库切片: userId={}, articleId={}", event.userId(), event.articleId());
            }
        } catch (Exception e) {
            log.warn("清理被删除文章 RAG 知识库跳过: articleId={}, reason={}", event.articleId(), e.getMessage());
        }
    }
}

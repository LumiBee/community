package com.lumibee.hive.service;

import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.rag.HybridRagRetriever;
import com.lumibee.hive.rag.MarkdownSectionSplitter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagChatServiceCompanionTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    void articleCompanionFallsBackToDatabaseContentWhenVectorStoreIsUnavailable() {
        ChatClient.Builder chatClientBuilder = mock(ChatClient.Builder.class);
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);

        when(chatClientBuilder.build()).thenReturn(chatClient);
        when(chatClient.prompt(any(Prompt.class))).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamSpec);
        when(streamSpec.content()).thenReturn(Flux.just("本文介绍了 ", "Redisson 分布式锁。"));

        Article article = new Article();
        article.setArticleId(77);
        article.setUserId(1L);
        article.setDeleted(0);
        article.setStatus(Article.ArticleStatus.published);
        article.setTitle("分布式锁实践");
        article.setContent("## 原理\n\n基于 Redisson 看门狗机制实现自动续期。\n\n## 注意事项\n\n避免长事务持锁。");

        ArticleMapper articleMapper = mock(ArticleMapper.class);
        when(articleMapper.selectById(77)).thenReturn(article);

        HybridRagRetriever retriever = new HybridRagRetriever(providerOf(null));
        RagChatService service = new RagChatService(
                chatClientBuilder,
                providerOf((VectorStore) null),
                retriever,
                providerOf((RagConversationService) null),
                providerOf(articleMapper),
                providerOf(new MarkdownSectionSplitter()));

        RagChatService.RagStreamSession session = service.createRagStreamSession(
                "看门狗怎么续期的？", 99L, null, "advanced", "conv-companion", 77);

        assertEquals("ARTICLE_COMPANION", session.getRouteType());
        assertFalse(session.getCitations().isEmpty());
        assertEquals(77, session.getCitations().get(0).getArticleId());

        String fullAnswer = session.getAnswerStream().collectList().block().stream().reduce("", String::concat);
        assertTrue(fullAnswer.contains("Redisson 分布式锁"));
    }
}

package com.lumibee.hive.tools;

import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.rag.HybridRagRetriever;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeBaseToolTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @AfterEach
    void tearDown() {
        AgentUserContext.clear();
    }

    @Test
    void rejectsAccessWhenNoAuthenticatedUserInContext() {
        AgentUserContext.clear();
        KnowledgeBaseTool tool = new KnowledgeBaseTool(
                providerOf(mock(VectorStore.class)), mock(HybridRagRetriever.class));

        String result = tool.searchPersonalKnowledgeBase("Redis 哨兵", "");
        assertTrue(result.contains("未检测到已登录用户"));
    }

    @Test
    void retrievesWithIsolatedUserIdFromAgentUserContext() {
        AgentUserContext.setCurrentUserId(42L);
        VectorStore vectorStore = mock(VectorStore.class);
        HybridRagRetriever retriever = mock(HybridRagRetriever.class);

        when(retriever.retrieve(
                eq(vectorStore), eq("分布式锁"), eq(42L), eq(null), eq("advanced"), eq(List.of()), eq(5),
                org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(HybridRagRetriever.RetrievalResult.builder()
                        .mode("advanced")
                        .routeType("SEMANTIC_COMPLEX")
                        .documents(List.of(new Document("d1", "使用 Redisson RLock 看门狗续期。", Map.of())))
                        .citations(List.of(RagCitationDTO.builder()
                                .index(1)
                                .sourceName("分布式锁指南.md")
                                .sectionTitle("分布式锁 > 续期")
                                .build()))
                        .build());

        KnowledgeBaseTool tool = new KnowledgeBaseTool(providerOf(vectorStore), retriever);
        String output = tool.searchPersonalKnowledgeBase("分布式锁", "");

        verify(retriever).retrieve(any(), eq("分布式锁"), eq(42L), eq(null), eq("advanced"), eq(List.of()), anyInt(),
                org.mockito.ArgumentMatchers.eq(false), org.mockito.ArgumentMatchers.eq(true));
        assertTrue(output.contains("《分布式锁指南.md》"));
        assertTrue(output.contains("Redisson RLock"));
    }
}

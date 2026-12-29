package com.lumibee.hive.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.KnowledgeDocumentMapper;
import com.lumibee.hive.mapper.RagEntityEdgeMapper;
import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.KnowledgeDocument;
import com.lumibee.hive.model.RagEntityEdge;
import com.lumibee.hive.model.RagParentChunk;
import com.lumibee.hive.rag.RagRetrievalCacheService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagOrphanReconcilerTest {

    @BeforeAll
    static void initMybatisLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Article.class);
        TableInfoHelper.initTableInfo(assistant, KnowledgeDocument.class);
        TableInfoHelper.initTableInfo(assistant, RagParentChunk.class);
        TableInfoHelper.initTableInfo(assistant, RagEntityEdge.class);
    }

    @SuppressWarnings("unchecked")
    @Test
    void reconcilesDeletedOrDraftArticlesAndBumpsCacheVersions() {
        VectorStore vectorStore = mock(VectorStore.class);
        ObjectProvider<VectorStore> vectorStoreProvider = mock(ObjectProvider.class);
        when(vectorStoreProvider.getIfAvailable()).thenReturn(vectorStore);

        RagRetrievalCacheService cacheService = mock(RagRetrievalCacheService.class);
        ObjectProvider<RagRetrievalCacheService> cacheProvider = mock(ObjectProvider.class);
        when(cacheProvider.getIfAvailable()).thenReturn(cacheService);

        ArticleMapper articleMapper = mock(ArticleMapper.class);
        KnowledgeDocumentMapper docMapper = mock(KnowledgeDocumentMapper.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);
        RagEntityEdgeMapper edgeMapper = mock(RagEntityEdgeMapper.class);

        Article active = new Article();
        active.setArticleId(10);
        when(articleMapper.selectList(any())).thenReturn(List.of(active));

        KnowledgeDocument keptDoc = new KnowledgeDocument();
        keptDoc.setId(1L);
        keptDoc.setUserId(100L);
        keptDoc.setDocType("article");
        keptDoc.setArticleId(10);
        keptDoc.setSourceName("article:10:modbus");
        keptDoc.setChunkIds("[\"v-keep-1\"]");

        KnowledgeDocument orphanDoc = new KnowledgeDocument();
        orphanDoc.setId(2L);
        orphanDoc.setUserId(200L);
        orphanDoc.setDocType("article");
        orphanDoc.setArticleId(99);
        orphanDoc.setSourceName("article:99:draft");
        orphanDoc.setChunkIds("[\"v-drop-1\",\"v-drop-2\"]");

        when(docMapper.selectList(any())).thenReturn(List.of(keptDoc, orphanDoc));
        when(parentMapper.delete(any())).thenReturn(3);
        when(edgeMapper.delete(any())).thenReturn(4);

        RagParentChunk strayParent = new RagParentChunk();
        strayParent.setId(77L);
        strayParent.setUserId(300L);
        strayParent.setDocType("article");
        strayParent.setSourceFilename("article:88:deleted");
        when(parentMapper.selectList(any())).thenReturn(List.of(strayParent));
        when(parentMapper.deleteById(77L)).thenReturn(1);

        RagEntityEdge strayEdge = new RagEntityEdge();
        strayEdge.setId(88L);
        strayEdge.setUserId(300L);
        strayEdge.setDocType("article");
        strayEdge.setSourceFilename("article:88:deleted");
        when(edgeMapper.selectList(any())).thenReturn(List.of(strayEdge));
        when(edgeMapper.deleteById(88L)).thenReturn(1);

        RagOrphanReconciler reconciler = new RagOrphanReconciler(
                vectorStoreProvider, articleMapper, docMapper, parentMapper, edgeMapper, cacheProvider, new ObjectMapper());

        RagOrphanReconciler.ReconcileReport report = reconciler.reconcileOrphanedArticleKnowledge();

        assertEquals(2, report.getScannedDocuments());
        assertEquals(1, report.getRemovedDocuments());
        assertEquals(2, report.getRemovedVectorChunks());
        assertEquals(4, report.getRemovedParentChunks());
        assertEquals(5, report.getRemovedGraphEdges());

        verify(vectorStore).delete(List.of("v-drop-1", "v-drop-2"));
        verify(docMapper).deleteById(2L);
        verify(docMapper, never()).deleteById(1L);
        verify(parentMapper).deleteById(77L);
        verify(edgeMapper).deleteById(88L);
        verify(cacheService).invalidateUserCache(200L);
        verify(cacheService).invalidateUserCache(300L);
        verify(cacheService).invalidateCommunityCache();
    }
}

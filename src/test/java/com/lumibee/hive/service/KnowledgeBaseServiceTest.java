package com.lumibee.hive.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.KnowledgeDocumentDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.KnowledgeDocumentMapper;
import com.lumibee.hive.model.KnowledgeDocument;
import com.lumibee.hive.rag.MarkdownSectionSplitter;
import com.lumibee.hive.rag.VectorIndexInitializer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeBaseServiceTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncSingleArticleReusesRecordByArticleIdWhenTitleChangesAndStampsModelMetadata() {
        VectorStore vectorStore = mock(VectorStore.class);
        KnowledgeDocumentMapper docMapper = mock(KnowledgeDocumentMapper.class);
        ArticleMapper articleMapper = mock(ArticleMapper.class);
        KnowledgeBaseService service = new KnowledgeBaseService(
                providerOf(vectorStore),
                providerOf((VectorIndexInitializer) null),
                docMapper,
                articleMapper,
                new MarkdownSectionSplitter(),
                new ObjectMapper(),
                "qwen3.7-text-embedding");

        KnowledgeDocument oldRecord = new KnowledgeDocument();
        oldRecord.setId(99L);
        oldRecord.setUserId(1L);
        oldRecord.setArticleId(42);
        oldRecord.setDocType("article");
        oldRecord.setSourceName("旧文章标题");
        oldRecord.setChunkIds("[\"old-chunk-1\",\"old-chunk-2\"]");

        when(docMapper.selectList(any())).thenReturn(List.of(oldRecord));

        KnowledgeDocumentDTO updated = service.syncSingleArticle(
                1L, 42, "新文章标题", "## 章节\n\n这是更新后的文章正文内容。");

        verify(vectorStore).delete(List.of("old-chunk-1", "old-chunk-2"));

        ArgumentCaptor<List<Document>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).accept(docsCaptor.capture());
        List<Document> stored = docsCaptor.getValue();
        assertFalse(stored.isEmpty());
        assertEquals("qwen3.7-text-embedding", stored.get(0).getMetadata().get("embedding_model"));
        assertEquals("v1-markdown-section", stored.get(0).getMetadata().get("splitter_version"));
        assertEquals("新文章标题", stored.get(0).getMetadata().get("source_filename"));

        verify(docMapper).updateById(oldRecord);
        assertEquals("新文章标题", updated.getSourceName());
        assertEquals("qwen3.7-text-embedding", updated.getEmbeddingModel());
    }

    @Test
    void deleteArticleFromKnowledgeBaseRemovesVectorsAndDatabaseRecords() {
        VectorStore vectorStore = mock(VectorStore.class);
        KnowledgeDocumentMapper docMapper = mock(KnowledgeDocumentMapper.class);
        ArticleMapper articleMapper = mock(ArticleMapper.class);
        KnowledgeBaseService service = new KnowledgeBaseService(
                providerOf(vectorStore),
                providerOf((VectorIndexInitializer) null),
                docMapper,
                articleMapper,
                new MarkdownSectionSplitter(),
                new ObjectMapper(),
                "qwen3.7-text-embedding");

        KnowledgeDocument record = new KnowledgeDocument();
        record.setId(77L);
        record.setUserId(5L);
        record.setArticleId(100);
        record.setDocType("article");
        record.setChunkIds("[\"chunk-a\"]");

        when(docMapper.selectList(any())).thenReturn(List.of(record));

        boolean removed = service.deleteArticleFromKnowledgeBase(5L, 100);
        assertTrue(removed);
        verify(vectorStore).delete(List.of("chunk-a"));
        verify(docMapper).deleteById(77L);
    }
}

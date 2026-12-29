package com.lumibee.hive.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.KnowledgeDocumentDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.KnowledgeDocumentMapper;
import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.KnowledgeDocument;
import com.lumibee.hive.model.RagParentChunk;
import com.lumibee.hive.rag.MarkdownSectionSplitter;
import com.lumibee.hive.rag.RagRetrievalCacheService;
import com.lumibee.hive.rag.VectorIndexInitializer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

        ArgumentCaptor<List<Document>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).accept(docsCaptor.capture());
        List<Document> stored = docsCaptor.getValue();
        assertFalse(stored.isEmpty());
        assertEquals("qwen3.7-text-embedding", stored.get(0).getMetadata().get("embedding_model"));
        assertEquals("v2-markdown-parent-child", stored.get(0).getMetadata().get("splitter_version"));
        assertEquals("public", stored.get(0).getMetadata().get("visibility"));
        assertEquals("新文章标题", stored.get(0).getMetadata().get("source_filename"));

        ArgumentCaptor<List<String>> deleteCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).delete(deleteCaptor.capture());
        assertEquals(2, deleteCaptor.getValue().size());
        assertTrue(deleteCaptor.getValue().containsAll(List.of("old-chunk-1", "old-chunk-2")));

        verify(docMapper).updateById(oldRecord);
        assertEquals("新文章标题", updated.getSourceName());
        assertEquals("qwen3.7-text-embedding", updated.getEmbeddingModel());
    }

    @Test
    @SuppressWarnings("unchecked")
    void storeChunkedDocumentsRollsBackNewVectorsAndPreservesOldOnesWhenDbTransactionFails() {
        VectorStore vectorStore = mock(VectorStore.class);
        KnowledgeDocumentMapper docMapper = mock(KnowledgeDocumentMapper.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);

        KnowledgeDocument oldRecord = new KnowledgeDocument();
        oldRecord.setId(55L);
        oldRecord.setUserId(7L);
        oldRecord.setDocType("markdown");
        oldRecord.setSourceName("guide.md");
        oldRecord.setChunkIds("[\"old-vec-1\"]");

        when(docMapper.selectList(any())).thenReturn(List.of(oldRecord));
        doAnswer(inv -> {
            throw new IllegalStateException("MySQL write failed");
        }).when(parentMapper).insertBatch(any());

        KnowledgeBaseService service = new KnowledgeBaseService(
                providerOf(vectorStore),
                providerOf((VectorIndexInitializer) null),
                docMapper,
                mock(ArticleMapper.class),
                new MarkdownSectionSplitter(),
                new ObjectMapper(),
                "qwen3.7-text-embedding",
                providerOf(parentMapper),
                providerOf((RagRetrievalCacheService) null),
                providerOf(null),
                providerOf(null));

        assertThrows(IllegalStateException.class, () -> service.ingestMarkdownContent(
                "guide.md", "# 标题\n\n测试事务失败时向量补偿回滚逻辑。", "markdown", null, 7L, 64L));

        ArgumentCaptor<List<String>> deleteCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).delete(deleteCaptor.capture());
        assertFalse(deleteCaptor.getValue().contains("old-vec-1"));
        assertFalse(deleteCaptor.getValue().isEmpty());
        verify(docMapper, never()).updateById(any(KnowledgeDocument.class));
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

    @Test
    void extractDocxMarkdownPreservesHeadingsAndTables() throws Exception {
        String docXml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>架构设计</w:t></w:r></w:p>
                    <w:p><w:r><w:t>系统采用混合检索架构。</w:t></w:r></w:p>
                    <w:tbl>
                      <w:tr><w:tc><w:p><w:r><w:t>策略</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>说明</w:t></w:r></w:p></w:tc></w:tr>
                      <w:tr><w:tc><w:p><w:r><w:t>RRF</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>多路融合</w:t></w:r></w:p></w:tc></w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
                """;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write(docXml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        KnowledgeBaseService service = new KnowledgeBaseService(
                providerOf(null), providerOf(null), mock(KnowledgeDocumentMapper.class),
                mock(ArticleMapper.class), new MarkdownSectionSplitter(), new ObjectMapper(), "qwen3.7-text-embedding");

        String md = service.extractDocxMarkdown(new ByteArrayInputStream(baos.toByteArray()));
        assertTrue(md.contains("# 架构设计"));
        assertTrue(md.contains("系统采用混合检索架构。"));
        assertTrue(md.contains("| 策略 | 说明 |"));
        assertTrue(md.contains("| RRF | 多路融合 |"));
    }

    @Test
    void cleanPdfPagesStripsRecurringHeadersAndFooters() {
        KnowledgeBaseService service = new KnowledgeBaseService(
                providerOf(null), providerOf(null), mock(KnowledgeDocumentMapper.class),
                mock(ArticleMapper.class), new MarkdownSectionSplitter(), new ObjectMapper(), "qwen3.7-text-embedding");

        List<Document> pages = List.of(
                new Document("LumiBee 技术白皮书\n正文第一页内容。\nConfidential", Map.of("page_number", 1)),
                new Document("LumiBee 技术白皮书\n正文第二页内容。\nConfidential", Map.of("page_number", 2)),
                new Document("LumiBee 技术白皮书\n正文第三页内容。\nConfidential", Map.of("page_number", 3))
        );

        List<MarkdownSectionSplitter.PageSectionInput> cleaned = service.cleanPdfPages(pages);
        assertEquals(3, cleaned.size());
        assertFalse(cleaned.get(0).text().contains("LumiBee 技术白皮书"));
        assertFalse(cleaned.get(0).text().contains("Confidential"));
        assertTrue(cleaned.get(0).text().contains("正文第一页内容。"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ingestMarkdownContentBatchesParentChunkInserts() {
        VectorStore vectorStore = mock(VectorStore.class);
        KnowledgeDocumentMapper docMapper = mock(KnowledgeDocumentMapper.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);

        when(docMapper.selectList(any())).thenReturn(List.of());

        KnowledgeBaseService service = new KnowledgeBaseService(
                providerOf(vectorStore),
                providerOf((VectorIndexInitializer) null),
                docMapper,
                mock(ArticleMapper.class),
                new MarkdownSectionSplitter(),
                new ObjectMapper(),
                "qwen3.7-text-embedding",
                providerOf(parentMapper),
                providerOf((RagRetrievalCacheService) null),
                providerOf(null),
                providerOf(null));

        KnowledgeDocumentDTO dto = service.ingestMarkdownContent(
                "mqtt.md", "# MQTT 协议\n\nQoS 1 通过 PUBACK 确认报文投递。", "markdown", null, 3L, 128L);

        assertEquals("mqtt.md", dto.getSourceName());
        ArgumentCaptor<List<RagParentChunk>> batchCaptor = ArgumentCaptor.forClass(List.class);
        verify(parentMapper).insertBatch(batchCaptor.capture());
        assertFalse(batchCaptor.getValue().isEmpty());
    }
}

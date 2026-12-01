package com.lumibee.hive.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.KnowledgeDocumentDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.KnowledgeDocumentMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.KnowledgeDocument;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@Log4j2
public class KnowledgeBaseService {

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final ArticleMapper articleMapper;
    private final ObjectMapper objectMapper;

    public KnowledgeBaseService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            KnowledgeDocumentMapper knowledgeDocumentMapper,
            ArticleMapper articleMapper,
            ObjectMapper objectMapper) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.knowledgeDocumentMapper = knowledgeDocumentMapper;
        this.articleMapper = articleMapper;
        this.objectMapper = objectMapper;
    }

    /**
     * 解析并向量化上传的 PDF，支持按用户隔离与同名文档自动去重覆盖。
     */
    public KnowledgeDocumentDTO processAndStorePdf(MultipartFile file, Long userId) throws IOException {
        VectorStore vectorStore = requireVectorStore();
        String originalFilename = StringUtils.cleanPath(
                file.getOriginalFilename() != null ? file.getOriginalFilename() : "document.pdf");

        File tempFile = File.createTempFile("rag-pdf-", ".pdf");
        try {
            file.transferTo(tempFile);

            PagePdfDocumentReader pdfReader = new PagePdfDocumentReader(
                    tempFile.toURI().toString(),
                    PdfDocumentReaderConfig.builder().build());
            List<Document> rawDocuments = pdfReader.get();

            TokenTextSplitter textSplitter = new TokenTextSplitter(600, 150, 5, 10000, true);
            List<Document> chunkedDocuments = textSplitter.split(rawDocuments);

            // 若该用户已上传过同名 PDF，先清理旧向量切片避免重复召回
            KnowledgeDocument existing = findExisting(userId, originalFilename, "pdf");
            if (existing != null) {
                deleteVectorsSafely(vectorStore, parseChunkIds(existing.getChunkIds()));
            }

            List<String> chunkIds = new ArrayList<>();
            for (Document doc : chunkedDocuments) {
                doc.getMetadata().put("user_id", String.valueOf(userId));
                doc.getMetadata().put("source_filename", originalFilename);
                doc.getMetadata().put("doc_type", "pdf");
                if (doc.getId() != null) {
                    chunkIds.add(doc.getId());
                }
            }

            if (!chunkedDocuments.isEmpty()) {
                vectorStore.accept(chunkedDocuments);
            }

            KnowledgeDocument saved = upsertDocumentRecord(
                    existing,
                    userId,
                    originalFilename,
                    "pdf",
                    null,
                    chunkedDocuments.size(),
                    chunkIds,
                    file.getSize());

            return toDto(saved);
        } finally {
            Files.deleteIfExists(tempFile.toPath());
        }
    }

    /**
     * 将当前用户在社区内已发布的文章一键同步到个人 RAG 知识库。
     */
    public Map<String, Object> syncUserPublishedArticles(Long userId) {
        VectorStore vectorStore = requireVectorStore();

        List<Article> publishedArticles = articleMapper.selectList(
                new LambdaQueryWrapper<Article>()
                        .eq(Article::getUserId, userId)
                        .eq(Article::getStatus, Article.ArticleStatus.published)
                        .eq(Article::getDeleted, 0)
                        .orderByDesc(Article::getGmtModified));

        if (publishedArticles == null || publishedArticles.isEmpty()) {
            return Map.of("syncedArticles", 0, "totalChunks", 0);
        }

        TokenTextSplitter textSplitter = new TokenTextSplitter(600, 150, 5, 10000, true);
        int syncedArticles = 0;
        int totalChunks = 0;

        for (Article article : publishedArticles) {
            if (article.getContent() == null || article.getContent().isBlank()) {
                continue;
            }
            String title = (article.getTitle() != null && !article.getTitle().isBlank())
                    ? article.getTitle().trim()
                    : "文章 #" + article.getArticleId();
            String fullText = "# " + title + "\n\n" + article.getContent();

            Map<String, Object> baseMeta = new HashMap<>();
            baseMeta.put("user_id", String.valueOf(userId));
            baseMeta.put("source_filename", title);
            baseMeta.put("doc_type", "article");
            baseMeta.put("article_id", article.getArticleId());

            List<Document> chunked = textSplitter.split(List.of(new Document(fullText, baseMeta)));

            KnowledgeDocument existing = findExisting(userId, title, "article");
            if (existing != null) {
                deleteVectorsSafely(vectorStore, parseChunkIds(existing.getChunkIds()));
            }

            List<String> chunkIds = new ArrayList<>();
            for (Document doc : chunked) {
                doc.getMetadata().put("user_id", String.valueOf(userId));
                doc.getMetadata().put("source_filename", title);
                doc.getMetadata().put("doc_type", "article");
                doc.getMetadata().put("article_id", article.getArticleId());
                if (doc.getId() != null) {
                    chunkIds.add(doc.getId());
                }
            }

            if (!chunked.isEmpty()) {
                vectorStore.accept(chunked);
            }

            upsertDocumentRecord(
                    existing,
                    userId,
                    title,
                    "article",
                    article.getArticleId(),
                    chunked.size(),
                    chunkIds,
                    fullText.getBytes(StandardCharsets.UTF_8).length);

            syncedArticles++;
            totalChunks += chunked.size();
        }

        return Map.of("syncedArticles", syncedArticles, "totalChunks", totalChunks);
    }

    /**
     * 获取当前用户知识库中的所有已入库文档列表。
     */
    public List<KnowledgeDocumentDTO> listUserDocuments(Long userId) {
        List<KnowledgeDocument> docs = knowledgeDocumentMapper.selectList(
                new LambdaQueryWrapper<KnowledgeDocument>()
                        .eq(KnowledgeDocument::getUserId, userId)
                        .orderByDesc(KnowledgeDocument::getGmtModified));
        return docs.stream().map(this::toDto).toList();
    }

    /**
     * 删除指定知识库文档及其在向量库中的切片。
     */
    public boolean deleteDocument(Long docId, Long userId) {
        KnowledgeDocument existing = knowledgeDocumentMapper.selectById(docId);
        if (existing == null) {
            return false;
        }
        if (!existing.getUserId().equals(userId)) {
            throw new SecurityException("无权删除他人的知识库文档");
        }

        List<String> chunkIds = parseChunkIds(existing.getChunkIds());
        if (!chunkIds.isEmpty()) {
            try {
                VectorStore vectorStore = vectorStoreProvider.getIfAvailable();
                if (vectorStore != null) {
                    deleteVectorsSafely(vectorStore, chunkIds);
                }
            } catch (Exception e) {
                log.warn("Elasticsearch 未启动，跳过向量切片删除，仅清理元数据记录: {}", e.getMessage());
            }
        }

        knowledgeDocumentMapper.deleteById(docId);
        return true;
    }

    private VectorStore requireVectorStore() {
        VectorStore vectorStore;
        try {
            vectorStore = vectorStoreProvider.getIfAvailable();
        } catch (Exception e) {
            throw new IllegalStateException("Elasticsearch 向量库未连接，请先启动 Elasticsearch 服务", e);
        }
        if (vectorStore == null) {
            throw new IllegalStateException("Elasticsearch 向量库未配置或不可用");
        }
        return vectorStore;
    }

    private KnowledgeDocument findExisting(Long userId, String sourceName, String docType) {
        return knowledgeDocumentMapper.selectOne(
                new LambdaQueryWrapper<KnowledgeDocument>()
                        .eq(KnowledgeDocument::getUserId, userId)
                        .eq(KnowledgeDocument::getSourceName, sourceName)
                        .eq(KnowledgeDocument::getDocType, docType));
    }

    private KnowledgeDocument upsertDocumentRecord(
            KnowledgeDocument existing,
            Long userId,
            String sourceName,
            String docType,
            Integer articleId,
            int chunkCount,
            List<String> chunkIds,
            long fileSize) {

        String chunkIdsJson = serializeChunkIds(chunkIds);
        LocalDateTime now = LocalDateTime.now();

        if (existing != null) {
            existing.setArticleId(articleId);
            existing.setChunkCount(chunkCount);
            existing.setChunkIds(chunkIdsJson);
            existing.setFileSize(fileSize);
            existing.setGmtModified(now);
            knowledgeDocumentMapper.updateById(existing);
            return existing;
        }

        KnowledgeDocument record = new KnowledgeDocument();
        record.setUserId(userId);
        record.setSourceName(sourceName);
        record.setDocType(docType);
        record.setArticleId(articleId);
        record.setChunkCount(chunkCount);
        record.setChunkIds(chunkIdsJson);
        record.setFileSize(fileSize);
        record.setGmtCreate(now);
        record.setGmtModified(now);
        knowledgeDocumentMapper.insert(record);
        return record;
    }

    private void deleteVectorsSafely(VectorStore vectorStore, List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return;
        }
        try {
            vectorStore.delete(chunkIds);
        } catch (Exception e) {
            log.warn("清理旧向量切片失败（已忽略）: {}", e.getMessage());
        }
    }

    private String serializeChunkIds(List<String> chunkIds) {
        try {
            return objectMapper.writeValueAsString(chunkIds);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<String> parseChunkIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private KnowledgeDocumentDTO toDto(KnowledgeDocument doc) {
        return KnowledgeDocumentDTO.builder()
                .id(doc.getId())
                .sourceName(doc.getSourceName())
                .docType(doc.getDocType())
                .articleId(doc.getArticleId())
                .chunkCount(doc.getChunkCount())
                .fileSize(doc.getFileSize())
                .gmtCreate(doc.getGmtCreate())
                .gmtModified(doc.getGmtModified())
                .build();
    }
}

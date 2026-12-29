package com.lumibee.hive.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.dto.KnowledgeDocumentDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.KnowledgeDocumentMapper;
import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.KnowledgeDocument;
import com.lumibee.hive.model.RagParentChunk;
import com.lumibee.hive.rag.KnowledgeGraphService;
import com.lumibee.hive.rag.MarkdownSectionSplitter;
import com.lumibee.hive.rag.RagRetrievalCacheService;
import com.lumibee.hive.rag.VectorIndexInitializer;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@Service
@Log4j2
public class KnowledgeBaseService {

    private static final int VECTOR_BATCH_SIZE = 10;
    private static final int DB_BATCH_SIZE = 100;
    private static final int MAX_DOCX_XML_BYTES = 10 * 1024 * 1024; // 10MB 防 Zip Bomb
    private static final String DEFAULT_EMBEDDING_MODEL = "qwen3.7-text-embedding";
    private static final String SPLITTER_PDF = "v2-pdf-parent-child";
    private static final String SPLITTER_MARKDOWN = "v2-markdown-parent-child";

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final ObjectProvider<VectorIndexInitializer> vectorIndexInitializerProvider;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final ArticleMapper articleMapper;
    private final MarkdownSectionSplitter markdownSectionSplitter;
    private final ObjectMapper objectMapper;
    private final String embeddingModel;
    private final ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider;
    private final ObjectProvider<RagRetrievalCacheService> retrievalCacheServiceProvider;
    private final ObjectProvider<KnowledgeGraphService> knowledgeGraphServiceProvider;
    private final ObjectProvider<TransactionTemplate> transactionTemplateProvider;

    public KnowledgeBaseService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            ObjectProvider<VectorIndexInitializer> vectorIndexInitializerProvider,
            KnowledgeDocumentMapper knowledgeDocumentMapper,
            ArticleMapper articleMapper,
            MarkdownSectionSplitter markdownSectionSplitter,
            ObjectMapper objectMapper) {
        this(vectorStoreProvider, vectorIndexInitializerProvider, knowledgeDocumentMapper,
                articleMapper, markdownSectionSplitter, objectMapper, DEFAULT_EMBEDDING_MODEL, null, null, null, null);
    }

    public KnowledgeBaseService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            ObjectProvider<VectorIndexInitializer> vectorIndexInitializerProvider,
            KnowledgeDocumentMapper knowledgeDocumentMapper,
            ArticleMapper articleMapper,
            MarkdownSectionSplitter markdownSectionSplitter,
            ObjectMapper objectMapper,
            String embeddingModel) {
        this(vectorStoreProvider, vectorIndexInitializerProvider, knowledgeDocumentMapper,
                articleMapper, markdownSectionSplitter, objectMapper, embeddingModel, null, null, null, null);
    }

    public KnowledgeBaseService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            ObjectProvider<VectorIndexInitializer> vectorIndexInitializerProvider,
            KnowledgeDocumentMapper knowledgeDocumentMapper,
            ArticleMapper articleMapper,
            MarkdownSectionSplitter markdownSectionSplitter,
            ObjectMapper objectMapper,
            String embeddingModel,
            ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider,
            ObjectProvider<RagRetrievalCacheService> retrievalCacheServiceProvider,
            ObjectProvider<KnowledgeGraphService> knowledgeGraphServiceProvider) {
        this(vectorStoreProvider, vectorIndexInitializerProvider, knowledgeDocumentMapper,
                articleMapper, markdownSectionSplitter, objectMapper, embeddingModel,
                parentChunkMapperProvider, retrievalCacheServiceProvider, knowledgeGraphServiceProvider, null);
    }

    @Autowired
    public KnowledgeBaseService(
            ObjectProvider<VectorStore> vectorStoreProvider,
            ObjectProvider<VectorIndexInitializer> vectorIndexInitializerProvider,
            KnowledgeDocumentMapper knowledgeDocumentMapper,
            ArticleMapper articleMapper,
            MarkdownSectionSplitter markdownSectionSplitter,
            ObjectMapper objectMapper,
            @Value("${spring.ai.dashscope.embedding.options.model:" + DEFAULT_EMBEDDING_MODEL + "}")
            String embeddingModel,
            ObjectProvider<RagParentChunkMapper> parentChunkMapperProvider,
            ObjectProvider<RagRetrievalCacheService> retrievalCacheServiceProvider,
            ObjectProvider<KnowledgeGraphService> knowledgeGraphServiceProvider,
            ObjectProvider<TransactionTemplate> transactionTemplateProvider) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.vectorIndexInitializerProvider = vectorIndexInitializerProvider;
        this.knowledgeDocumentMapper = knowledgeDocumentMapper;
        this.articleMapper = articleMapper;
        this.markdownSectionSplitter = markdownSectionSplitter;
        this.objectMapper = objectMapper;
        this.embeddingModel = (embeddingModel == null || embeddingModel.isBlank())
                ? DEFAULT_EMBEDDING_MODEL
                : embeddingModel.trim();
        this.parentChunkMapperProvider = parentChunkMapperProvider;
        this.retrievalCacheServiceProvider = retrievalCacheServiceProvider;
        this.knowledgeGraphServiceProvider = knowledgeGraphServiceProvider;
        this.transactionTemplateProvider = transactionTemplateProvider;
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

            List<MarkdownSectionSplitter.PageSectionInput> cleanedPages = cleanPdfPages(rawDocuments);
            Map<String, Object> baseMeta = new HashMap<>();
            baseMeta.put("user_id", String.valueOf(userId));
            baseMeta.put("source_filename", originalFilename);
            baseMeta.put("doc_type", "pdf");

            String keyPrefix = buildParentKeyPrefix(userId, "pdf");
            MarkdownSectionSplitter.ParentChildResult splitResult =
                    markdownSectionSplitter.splitPagesParentChild(originalFilename, cleanedPages, baseMeta, keyPrefix);
            if (splitResult.childDocuments().isEmpty()) {
                throw new IllegalArgumentException("PDF 文档中未提取到有效文本: " + originalFilename);
            }

            KnowledgeDocument saved = storeChunkedDocuments(
                    vectorStore,
                    userId,
                    originalFilename,
                    "pdf",
                    null,
                    splitResult.parents(),
                    splitResult.childDocuments(),
                    file.getSize(),
                    SPLITTER_PDF);

            return toDto(saved);
        } finally {
            Files.deleteIfExists(tempFile.toPath());
        }
    }

    /**
     * 解析并向量化上传的 Markdown / 纯文本文档，支持结构化章节切分与同名覆盖。
     */
    public KnowledgeDocumentDTO processAndStoreMarkdown(MultipartFile file, Long userId) throws IOException {
        String originalFilename = StringUtils.cleanPath(
                file.getOriginalFilename() != null ? file.getOriginalFilename() : "document.md");
        String content = new String(file.getBytes(), StandardCharsets.UTF_8);
        return ingestMarkdownContent(originalFilename, content, "markdown", null, userId, file.getSize());
    }

    /**
     * 解析并向量化上传的 Word (.docx) 文档（提取标题层级与表格结构，禁用外部 DTD 实体）。
     */
    public KnowledgeDocumentDTO processAndStoreDocx(MultipartFile file, Long userId) throws IOException {
        String originalFilename = StringUtils.cleanPath(
                file.getOriginalFilename() != null ? file.getOriginalFilename() : "document.docx");
        String extractedText = extractDocxMarkdown(file.getInputStream());
        if (extractedText.isBlank()) {
            throw new IllegalArgumentException("DOCX 文档中未提取到有效文本: " + originalFilename);
        }
        return ingestMarkdownContent(originalFilename, extractedText, "docx", null, userId, file.getSize());
    }

    /**
     * 将单篇社区文章增量同步到个人 RAG 知识库（用于发布/更新后异步触发）。
     */
    public KnowledgeDocumentDTO syncSingleArticle(Long userId, Integer articleId, String title, String content) {
        String safeTitle = (title != null && !title.isBlank())
                ? title.trim()
                : "文章 #" + articleId;
        String fullText = "# " + safeTitle + "\n\n" + content;
        return ingestMarkdownContent(
                safeTitle,
                fullText,
                "article",
                articleId,
                userId,
                fullText.getBytes(StandardCharsets.UTF_8).length);
    }

    List<MarkdownSectionSplitter.PageSectionInput> cleanPdfPages(List<Document> rawPages) {
        if (rawPages == null || rawPages.isEmpty()) {
            return List.of();
        }
        List<List<String>> pageLines = new ArrayList<>(rawPages.size());
        Map<String, Integer> boundaryLineFreq = new HashMap<>();

        for (Document pageDoc : rawPages) {
            String text = pageDoc.getText() != null ? pageDoc.getText().replace("\r\n", "\n") : "";
            List<String> lines = new ArrayList<>();
            for (String rawLine : text.split("\n")) {
                String trimmed = rawLine.trim();
                if (!trimmed.isEmpty()) {
                    lines.add(trimmed);
                }
            }
            pageLines.add(lines);

            if (rawPages.size() >= 3 && !lines.isEmpty()) {
                Set<String> seenOnPage = new HashSet<>();
                seenOnPage.add(lines.get(0));
                seenOnPage.add(lines.get(lines.size() - 1));
                for (String candidate : seenOnPage) {
                    if (candidate.length() <= 80) {
                        boundaryLineFreq.merge(candidate, 1, Integer::sum);
                    }
                }
            }
        }

        int repeatThreshold = Math.max(2, (int) Math.ceil(rawPages.size() * 0.4));
        Set<String> noiseLines = new HashSet<>();
        for (Map.Entry<String, Integer> entry : boundaryLineFreq.entrySet()) {
            if (entry.getValue() >= repeatThreshold) {
                noiseLines.add(entry.getKey());
            }
        }

        List<MarkdownSectionSplitter.PageSectionInput> cleaned = new ArrayList<>(rawPages.size());
        for (int i = 0; i < rawPages.size(); i++) {
            Document pageDoc = rawPages.get(i);
            Object rawPageNum = pageDoc.getMetadata() != null ? pageDoc.getMetadata().get("page_number") : null;
            int pageNumber = (rawPageNum instanceof Number n) ? n.intValue() : (i + 1);

            List<String> lines = pageLines.get(i);
            StringBuilder sb = new StringBuilder();
            for (String line : lines) {
                if (noiseLines.contains(line)) {
                    continue;
                }
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(line);
            }
            String body = sb.toString().trim();
            if (!body.isEmpty()) {
                cleaned.add(new MarkdownSectionSplitter.PageSectionInput(pageNumber, body));
            }
        }
        return cleaned;
    }

    String extractDocxMarkdown(InputStream inputStream) throws IOException {
        byte[] documentXmlBytes = null;
        try (ZipInputStream zis = new ZipInputStream(inputStream)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if ("word/document.xml".equals(entry.getName())) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int totalRead = 0;
                    int bytesRead;
                    while ((bytesRead = zis.read(buffer)) != -1) {
                        totalRead += bytesRead;
                        if (totalRead > MAX_DOCX_XML_BYTES) {
                            throw new IllegalArgumentException("DOCX 文档解压体积超出安全限制（10MB）");
                        }
                        baos.write(buffer, 0, bytesRead);
                    }
                    documentXmlBytes = baos.toByteArray();
                    break;
                }
            }
        }
        if (documentXmlBytes == null || documentXmlBytes.length == 0) {
            throw new IllegalArgumentException("无效的 DOCX 文件：缺少 word/document.xml");
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setNamespaceAware(true);

            var builder = factory.newDocumentBuilder();
            var xmlDoc = builder.parse(new ByteArrayInputStream(documentXmlBytes));

            NodeList bodyNodes = xmlDoc.getElementsByTagNameNS("*", "body");
            StringBuilder markdownBuilder = new StringBuilder();
            if (bodyNodes.getLength() > 0) {
                NodeList children = bodyNodes.item(0).getChildNodes();
                for (int i = 0; i < children.getLength(); i++) {
                    Node child = children.item(i);
                    if (child.getNodeType() != Node.ELEMENT_NODE) {
                        continue;
                    }
                    String localName = child.getLocalName();
                    if ("p".equals(localName)) {
                        appendDocxParagraph((Element) child, markdownBuilder);
                    } else if ("tbl".equals(localName)) {
                        appendDocxTable((Element) child, markdownBuilder);
                    }
                }
            } else {
                NodeList paragraphs = xmlDoc.getElementsByTagNameNS("*", "p");
                for (int i = 0; i < paragraphs.getLength(); i++) {
                    if (paragraphs.item(i) instanceof Element elem) {
                        appendDocxParagraph(elem, markdownBuilder);
                    }
                }
            }
            return markdownBuilder.toString().trim();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("解析 DOCX XML 内容失败: " + e.getMessage(), e);
        }
    }

    private void appendDocxParagraph(Element paragraph, StringBuilder out) {
        String text = paragraph.getTextContent();
        if (text == null || text.isBlank()) {
            return;
        }
        String trimmed = text.trim();
        int headingLevel = resolveDocxHeadingLevel(paragraph);
        if (headingLevel > 0) {
            out.append("#".repeat(Math.min(4, headingLevel))).append(' ').append(trimmed).append("\n\n");
        } else {
            out.append(trimmed).append("\n\n");
        }
    }

    private int resolveDocxHeadingLevel(Element paragraph) {
        NodeList pStyles = paragraph.getElementsByTagNameNS("*", "pStyle");
        if (pStyles.getLength() == 0) {
            return 0;
        }
        if (pStyles.item(0) instanceof Element styleElem) {
            String val = styleElem.getAttributeNS("http://schemas.openxmlformats.org/wordprocessingml/2006/main", "val");
            if (val == null || val.isBlank()) {
                val = styleElem.getAttribute("w:val");
            }
            if (val == null || val.isBlank()) {
                val = styleElem.getAttribute("val");
            }
            if (val == null) {
                return 0;
            }
            String lower = val.trim().toLowerCase(Locale.ROOT);
            if ("title".equals(lower) || "heading1".equals(lower) || "1".equals(lower)) return 1;
            if ("subtitle".equals(lower) || "heading2".equals(lower) || "2".equals(lower)) return 2;
            if ("heading3".equals(lower) || "3".equals(lower)) return 3;
            if ("heading4".equals(lower) || "4".equals(lower)) return 4;
        }
        return 0;
    }

    private void appendDocxTable(Element table, StringBuilder out) {
        NodeList rowNodes = table.getElementsByTagNameNS("*", "tr");
        List<List<String>> rows = new ArrayList<>();
        int maxCols = 0;
        for (int r = 0; r < rowNodes.getLength(); r++) {
            if (!(rowNodes.item(r) instanceof Element rowElem)) {
                continue;
            }
            NodeList cellNodes = rowElem.getElementsByTagNameNS("*", "tc");
            List<String> cells = new ArrayList<>();
            for (int c = 0; c < cellNodes.getLength(); c++) {
                String raw = cellNodes.item(c).getTextContent();
                String cellText = raw != null
                        ? raw.replaceAll("\\s+", " ").replace("|", "\\|").trim()
                        : "";
                cells.add(cellText);
            }
            if (!cells.isEmpty()) {
                maxCols = Math.max(maxCols, cells.size());
                rows.add(cells);
            }
        }
        if (rows.isEmpty() || maxCols == 0) {
            return;
        }
        for (int r = 0; r < rows.size(); r++) {
            List<String> cells = rows.get(r);
            out.append('|');
            for (int c = 0; c < maxCols; c++) {
                out.append(' ').append(c < cells.size() ? cells.get(c) : "").append(" |");
            }
            out.append('\n');
            if (r == 0) {
                out.append('|');
                for (int c = 0; c < maxCols; c++) {
                    out.append(" --- |");
                }
                out.append('\n');
            }
        }
        out.append('\n');
    }

    public KnowledgeDocumentDTO ingestMarkdownContent(
            String sourceName,
            String content,
            String docType,
            Integer articleId,
            Long userId,
            long fileSize) {
        VectorStore vectorStore = requireVectorStore();
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("文档内容为空: " + sourceName);
        }

        Map<String, Object> baseMeta = new HashMap<>();
        baseMeta.put("user_id", String.valueOf(userId));
        baseMeta.put("source_filename", sourceName);
        baseMeta.put("doc_type", docType);
        if (articleId != null) {
            baseMeta.put("article_id", articleId);
        }

        String keyPrefix = buildParentKeyPrefix(userId, docType);
        MarkdownSectionSplitter.ParentChildResult splitResult =
                markdownSectionSplitter.splitParentChild(sourceName, content, baseMeta, keyPrefix);
        if (splitResult.childDocuments().isEmpty()) {
            throw new IllegalArgumentException("文档无可提取的文本内容: " + sourceName);
        }

        KnowledgeDocument saved = storeChunkedDocuments(
                vectorStore,
                userId,
                sourceName,
                docType,
                articleId,
                splitResult.parents(),
                splitResult.childDocuments(),
                fileSize,
                SPLITTER_MARKDOWN);
        return toDto(saved);
    }

    /**
     * 导入内置物联网研发基准文档语料（MQTT / ESP32 / STM32 / Modbus / CoAP）至当前用户知识库。
     */
    public Map<String, Object> seedBuiltInIotCorpus(Long userId) throws IOException {
        requireVectorStore();
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = resolver.getResources("classpath*:rag/iot-corpus/*.md");
        List<Resource> sorted = new ArrayList<>(List.of(resources));
        sorted.sort((a, b) -> {
            String na = a.getFilename() != null ? a.getFilename() : "";
            String nb = b.getFilename() != null ? b.getFilename() : "";
            return na.compareTo(nb);
        });

        List<KnowledgeDocumentDTO> seeded = new ArrayList<>();
        int totalChunks = 0;
        for (Resource resource : sorted) {
            String name = resource.getFilename();
            if (name == null || name.isBlank() || !resource.exists()) {
                continue;
            }
            try (InputStream is = resource.getInputStream()) {
                byte[] bytes = is.readAllBytes();
                String content = new String(bytes, StandardCharsets.UTF_8);
                KnowledgeDocumentDTO dto = ingestMarkdownContent(
                        name, content, "markdown", null, userId, bytes.length);
                seeded.add(dto);
                totalChunks += dto.getChunkCount() != null ? dto.getChunkCount() : 0;
            }
        }
        return Map.of(
                "seededDocuments", seeded.size(),
                "totalChunks", totalChunks,
                "documents", seeded);
    }

    /**
     * 将当前用户在社区内已发布的文章一键同步到个人 RAG 知识库。
     */
    public Map<String, Object> syncUserPublishedArticles(Long userId) {
        requireVectorStore();

        List<Article> publishedArticles = articleMapper.selectList(
                new LambdaQueryWrapper<Article>()
                        .eq(Article::getUserId, userId)
                        .eq(Article::getStatus, Article.ArticleStatus.published)
                        .eq(Article::getDeleted, 0)
                        .orderByDesc(Article::getGmtModified));

        if (publishedArticles == null || publishedArticles.isEmpty()) {
            return Map.of("syncedArticles", 0, "totalChunks", 0);
        }

        int syncedArticles = 0;
        int totalChunks = 0;

        for (Article article : publishedArticles) {
            if (article.getContent() == null || article.getContent().isBlank()) {
                continue;
            }
            KnowledgeDocumentDTO dto = syncSingleArticle(
                    userId, article.getArticleId(), article.getTitle(), article.getContent());
            syncedArticles++;
            totalChunks += dto.getChunkCount() != null ? dto.getChunkCount() : 0;
        }

        return Map.of("syncedArticles", syncedArticles, "totalChunks", totalChunks);
    }

    private KnowledgeDocument storeChunkedDocuments(
            VectorStore vectorStore,
            Long userId,
            String sourceName,
            String docType,
            Integer articleId,
            List<MarkdownSectionSplitter.ParentChunk> parentChunks,
            List<Document> chunkedDocuments,
            long fileSize,
            String splitterVersion) {
        List<KnowledgeDocument> existingList = findExistingDocuments(userId, sourceName, docType, articleId);
        KnowledgeDocument existing = existingList.isEmpty() ? null : existingList.get(0);
        Set<String> oldChunkIds = new HashSet<>();
        for (KnowledgeDocument oldDoc : existingList) {
            oldChunkIds.addAll(parseChunkIds(oldDoc.getChunkIds()));
        }

        String visibility = "article".equals(docType) ? "public" : "private";
        List<String> chunkIds = new ArrayList<>();
        int total = chunkedDocuments.size();
        for (int i = 0; i < total; i++) {
            Document doc = chunkedDocuments.get(i);
            doc.getMetadata().put("user_id", String.valueOf(userId));
            doc.getMetadata().put("source_filename", sourceName);
            doc.getMetadata().put("doc_type", docType);
            doc.getMetadata().put("visibility", visibility);
            doc.getMetadata().put("embedding_model", embeddingModel);
            doc.getMetadata().put("splitter_version", splitterVersion);
            doc.getMetadata().putIfAbsent("chunk_index", i);
            doc.getMetadata().putIfAbsent("total_chunks", total);
            if (articleId != null) {
                doc.getMetadata().put("article_id", articleId);
            }
            if (doc.getId() != null) {
                chunkIds.add(doc.getId());
            }
        }

        VectorIndexInitializer initializer = vectorIndexInitializerProvider.getIfAvailable();
        if (initializer != null) {
            initializer.ensureIndexAndIkReadySync();
        }

        List<String> writtenChunkIds = new ArrayList<>(total);
        try {
            for (int start = 0; start < total; start += VECTOR_BATCH_SIZE) {
                int end = Math.min(total, start + VECTOR_BATCH_SIZE);
                List<Document> batch = chunkedDocuments.subList(start, end);
                vectorStore.accept(batch);
                for (Document d : batch) {
                    if (d.getId() != null) {
                        writtenChunkIds.add(d.getId());
                    }
                }
            }
        } catch (RuntimeException ex) {
            if (!writtenChunkIds.isEmpty()) {
                deleteVectorsSafely(vectorStore, writtenChunkIds);
            }
            throw ex;
        }

        // 先写新向量再持久化 MySQL 事务；若 MySQL 回滚则补偿删除新写入的向量
        TransactionTemplate txTemplate = transactionTemplateProvider != null
                ? transactionTemplateProvider.getIfAvailable()
                : null;
        KnowledgeDocument saved;
        try {
            saved = txTemplate != null
                    ? txTemplate.execute(status -> persistDocumentMetadataInTx(
                            existingList, existing, userId, sourceName, docType, articleId,
                            parentChunks, chunkedDocuments.size(), chunkIds, fileSize, splitterVersion))
                    : persistDocumentMetadataInTx(
                            existingList, existing, userId, sourceName, docType, articleId,
                            parentChunks, chunkedDocuments.size(), chunkIds, fileSize, splitterVersion);
        } catch (RuntimeException ex) {
            deleteVectorsSafely(vectorStore, writtenChunkIds.isEmpty() ? chunkIds : writtenChunkIds);
            throw ex;
        }

        oldChunkIds.removeAll(new HashSet<>(chunkIds));
        if (!oldChunkIds.isEmpty()) {
            deleteVectorsSafely(vectorStore, new ArrayList<>(oldChunkIds));
        }

        invalidateRetrievalCache(userId, "article".equals(docType));
        return saved;
    }

    private KnowledgeDocument persistDocumentMetadataInTx(
            List<KnowledgeDocument> existingList,
            KnowledgeDocument existing,
            Long userId,
            String sourceName,
            String docType,
            Integer articleId,
            List<MarkdownSectionSplitter.ParentChunk> parentChunks,
            int chunkCount,
            List<String> chunkIds,
            long fileSize,
            String splitterVersion) {
        for (int i = 1; i < existingList.size(); i++) {
            knowledgeDocumentMapper.deleteById(existingList.get(i).getId());
        }
        deleteExistingParentChunks(userId, existing != null ? existing.getSourceName() : sourceName, docType, articleId);
        persistParentChunks(userId, sourceName, docType, articleId, parentChunks);
        indexKnowledgeGraph(userId, sourceName, existing != null ? existing.getSourceName() : null, parentChunks);
        return upsertDocumentRecord(
                existing,
                userId,
                sourceName,
                docType,
                articleId,
                chunkCount,
                chunkIds,
                fileSize,
                splitterVersion);
    }

    private String buildParentKeyPrefix(Long userId, String docType) {
        return (userId != null ? userId : 0L) + ":" + docType + ":" + UUID.randomUUID().toString().substring(0, 8);
    }

    private void deleteExistingParentChunks(Long userId, String sourceName, String docType, Integer articleId) {
        RagParentChunkMapper mapper = parentChunkMapperProvider != null
                ? parentChunkMapperProvider.getIfAvailable()
                : null;
        if (mapper == null || userId == null) {
            return;
        }
        if (articleId != null && "article".equals(docType)) {
            mapper.delete(new LambdaQueryWrapper<RagParentChunk>()
                    .eq(RagParentChunk::getUserId, userId)
                    .eq(RagParentChunk::getArticleId, articleId)
                    .eq(RagParentChunk::getDocType, docType));
        } else {
            mapper.delete(new LambdaQueryWrapper<RagParentChunk>()
                    .eq(RagParentChunk::getUserId, userId)
                    .eq(RagParentChunk::getSourceFilename, sourceName)
                    .eq(RagParentChunk::getDocType, docType));
        }
    }

    private void persistParentChunks(
            Long userId,
            String sourceName,
            String docType,
            Integer articleId,
            List<MarkdownSectionSplitter.ParentChunk> parentChunks) {
        RagParentChunkMapper mapper = parentChunkMapperProvider != null
                ? parentChunkMapperProvider.getIfAvailable()
                : null;
        if (mapper == null || parentChunks == null || parentChunks.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        List<RagParentChunk> entities = new ArrayList<>(parentChunks.size());
        for (MarkdownSectionSplitter.ParentChunk parent : parentChunks) {
            RagParentChunk entity = new RagParentChunk();
            entity.setParentKey(parent.parentKey());
            entity.setUserId(userId);
            entity.setDocType(docType);
            entity.setSourceFilename(sourceName);
            entity.setArticleId(articleId);
            entity.setSectionTitle(parent.sectionTitle());
            entity.setPageNumber(parent.pageNumber());
            entity.setChunkOrder(parent.chunkOrder());
            entity.setContent(parent.content());
            entity.setGmtCreate(now);
            entities.add(entity);
        }
        for (int start = 0; start < entities.size(); start += DB_BATCH_SIZE) {
            int end = Math.min(entities.size(), start + DB_BATCH_SIZE);
            mapper.insertBatch(entities.subList(start, end));
        }
    }

    private void invalidateRetrievalCache(Long userId, boolean includeCommunity) {
        RagRetrievalCacheService cacheService = retrievalCacheServiceProvider != null
                ? retrievalCacheServiceProvider.getIfAvailable()
                : null;
        if (cacheService != null) {
            cacheService.invalidateUserCache(userId);
            if (includeCommunity) {
                cacheService.invalidateCommunityCache();
            }
        }
    }

    private void indexKnowledgeGraph(
            Long userId,
            String sourceName,
            String oldSourceName,
            List<MarkdownSectionSplitter.ParentChunk> parentChunks) {
        KnowledgeGraphService graphService = knowledgeGraphServiceProvider != null
                ? knowledgeGraphServiceProvider.getIfAvailable()
                : null;
        if (graphService == null) {
            return;
        }
        if (oldSourceName != null && !oldSourceName.equals(sourceName)) {
            graphService.deleteDocumentGraph(userId, oldSourceName);
        }
        graphService.indexDocumentGraph(userId, sourceName, parentChunks);
    }

    private void deleteKnowledgeGraph(Long userId, String sourceName) {
        KnowledgeGraphService graphService = knowledgeGraphServiceProvider != null
                ? knowledgeGraphServiceProvider.getIfAvailable()
                : null;
        if (graphService != null && sourceName != null) {
            graphService.deleteDocumentGraph(userId, sourceName);
        }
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

        deleteExistingParentChunks(userId, existing.getSourceName(), existing.getDocType(), existing.getArticleId());
        deleteKnowledgeGraph(userId, existing.getSourceName());
        knowledgeDocumentMapper.deleteById(docId);
        invalidateRetrievalCache(userId, "article".equals(existing.getDocType()));
        return true;
    }

    /**
     * 按站内文章 ID 清理个人 RAG 知识库文档与向量切片（用于文章删除后的同步清理）。
     */
    public boolean deleteArticleFromKnowledgeBase(Long userId, Integer articleId) {
        if (userId == null || articleId == null) {
            return false;
        }
        List<KnowledgeDocument> docs = knowledgeDocumentMapper.selectList(
                new LambdaQueryWrapper<KnowledgeDocument>()
                        .eq(KnowledgeDocument::getUserId, userId)
                        .eq(KnowledgeDocument::getArticleId, articleId)
                        .eq(KnowledgeDocument::getDocType, "article"));
        if (docs == null || docs.isEmpty()) {
            return false;
        }
        VectorStore vectorStore = null;
        try {
            vectorStore = vectorStoreProvider.getIfAvailable();
        } catch (Exception e) {
            log.warn("Elasticsearch 未启动，跳过删除文章向量切片: articleId={}, reason={}", articleId, e.getMessage());
        }
        for (KnowledgeDocument doc : docs) {
            if (vectorStore != null) {
                deleteVectorsSafely(vectorStore, parseChunkIds(doc.getChunkIds()));
            }
            deleteKnowledgeGraph(userId, doc.getSourceName());
            knowledgeDocumentMapper.deleteById(doc.getId());
        }
        deleteExistingParentChunks(userId, null, "article", articleId);
        invalidateRetrievalCache(userId, true);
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

    private List<KnowledgeDocument> findExistingDocuments(
            Long userId, String sourceName, String docType, Integer articleId) {
        if (articleId != null && "article".equals(docType)) {
            List<KnowledgeDocument> byArticleId = knowledgeDocumentMapper.selectList(
                    new LambdaQueryWrapper<KnowledgeDocument>()
                            .eq(KnowledgeDocument::getUserId, userId)
                            .eq(KnowledgeDocument::getArticleId, articleId)
                            .eq(KnowledgeDocument::getDocType, docType));
            if (byArticleId != null && !byArticleId.isEmpty()) {
                return byArticleId;
            }
        }
        List<KnowledgeDocument> byName = knowledgeDocumentMapper.selectList(
                new LambdaQueryWrapper<KnowledgeDocument>()
                        .eq(KnowledgeDocument::getUserId, userId)
                        .eq(KnowledgeDocument::getSourceName, sourceName)
                        .eq(KnowledgeDocument::getDocType, docType));
        return byName != null ? byName : List.of();
    }

    private KnowledgeDocument upsertDocumentRecord(
            KnowledgeDocument existing,
            Long userId,
            String sourceName,
            String docType,
            Integer articleId,
            int chunkCount,
            List<String> chunkIds,
            long fileSize,
            String splitterVersion) {

        String chunkIdsJson = serializeChunkIds(chunkIds);
        LocalDateTime now = LocalDateTime.now();

        if (existing != null) {
            existing.setSourceName(sourceName);
            existing.setArticleId(articleId);
            existing.setChunkCount(chunkCount);
            existing.setChunkIds(chunkIdsJson);
            existing.setFileSize(fileSize);
            existing.setEmbeddingModel(embeddingModel);
            existing.setSplitterVersion(splitterVersion);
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
        record.setEmbeddingModel(embeddingModel);
        record.setSplitterVersion(splitterVersion);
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
                .embeddingModel(doc.getEmbeddingModel())
                .splitterVersion(doc.getSplitterVersion())
                .gmtCreate(doc.getGmtCreate())
                .gmtModified(doc.getGmtModified())
                .build();
    }
}

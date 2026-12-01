package com.lumibee.hive.service;

import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

@Service
public class KnowledgeBaseService {

    private final ObjectProvider<VectorStore> vectorStoreProvider;

    public KnowledgeBaseService(ObjectProvider<VectorStore> vectorStoreProvider) {
        this.vectorStoreProvider = vectorStoreProvider;
    }

    public void processAndStorePdf(MultipartFile file) throws IOException {
        VectorStore vectorStore;
        try {
            vectorStore = vectorStoreProvider.getIfAvailable();
        } catch (Exception e) {
            throw new IllegalStateException("Elasticsearch 向量库未连接，请先启动 Elasticsearch 服务", e);
        }
        if (vectorStore == null) {
            throw new IllegalStateException("Elasticsearch 向量库未配置或不可用");
        }

        File tempFile = File.createTempFile("pdf", ".pdf");
        try {
            file.transferTo(tempFile);

            // 加载与解析 PDF
            PagePdfDocumentReader pdfReader = new PagePdfDocumentReader(tempFile.toURI().toString(),
                    PdfDocumentReaderConfig.builder().build());
            List<Document> documents = pdfReader.get();

            // 文本切片
            TokenTextSplitter textSplitter = new TokenTextSplitter(800, 200, 5, 10000, true);
            List<Document> chunkedDocuments = textSplitter.split(documents);

            // 元数据打标
            String originalFilename = file.getOriginalFilename();
            chunkedDocuments.forEach(doc -> {
                doc.getMetadata().put("source_filename", originalFilename);
                doc.getMetadata().put("doc_type", "pdf");
            });

            // 向量化并写入 ES
            vectorStore.accept(chunkedDocuments);
        } finally {
            Files.deleteIfExists(tempFile.toPath());
        }
    }
}

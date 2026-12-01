CREATE TABLE IF NOT EXISTS knowledge_documents (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    source_name VARCHAR(255) NOT NULL COMMENT '文档名称（PDF文件名或文章标题）',
    doc_type VARCHAR(32) NOT NULL DEFAULT 'pdf' COMMENT '文档类型: pdf | article',
    article_id INT NULL COMMENT '关联的站内文章ID（仅doc_type=article时有值）',
    chunk_count INT NOT NULL DEFAULT 0 COMMENT '向量切片数量',
    chunk_ids MEDIUMTEXT NULL COMMENT 'ES向量库切片ID列表(JSON数组)',
    file_size BIGINT NOT NULL DEFAULT 0 COMMENT '文件或正文大小(字节)',
    gmt_create DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    gmt_modified DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_user_source_type (user_id, source_name, doc_type),
    KEY idx_knowledge_user_modified (user_id, gmt_modified)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='RAG知识库文档元数据表';

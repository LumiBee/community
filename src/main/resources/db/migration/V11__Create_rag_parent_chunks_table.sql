CREATE TABLE IF NOT EXISTS rag_parent_chunks (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    parent_key VARCHAR(128) NOT NULL COMMENT '父块全局唯一键',
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    doc_type VARCHAR(32) NOT NULL COMMENT '文档类型',
    source_filename VARCHAR(255) NOT NULL COMMENT '来源文档名称',
    article_id INT NULL COMMENT '关联站内文章ID',
    section_title VARCHAR(512) NULL COMMENT '章节面包屑',
    page_number INT NULL COMMENT '页码(PDF适用)',
    chunk_order INT NOT NULL DEFAULT 0 COMMENT '文档内父块顺序',
    content MEDIUMTEXT NOT NULL COMMENT '父块完整上下文文本',
    gmt_create DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_rag_parent_key (parent_key),
    KEY idx_rag_parent_user_doc (user_id, source_filename, chunk_order),
    KEY idx_rag_parent_article (user_id, article_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='RAG 父级上下文切片表';

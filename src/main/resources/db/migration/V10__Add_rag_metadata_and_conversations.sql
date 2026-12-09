ALTER TABLE knowledge_documents
    ADD COLUMN embedding_model VARCHAR(128) NULL COMMENT '写入向量库时使用的Embedding模型',
    ADD COLUMN splitter_version VARCHAR(32) NULL DEFAULT 'v1' COMMENT '切片策略版本',
    ADD INDEX idx_knowledge_user_article (user_id, article_id, doc_type);

CREATE TABLE IF NOT EXISTS rag_conversation_messages (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    session_key VARCHAR(128) NOT NULL COMMENT '会话隔离键',
    user_id BIGINT NULL COMMENT '所属用户ID',
    conversation_id VARCHAR(96) NOT NULL COMMENT '前端会话ID',
    assistant_type VARCHAR(32) NOT NULL DEFAULT 'rag' COMMENT '助手类型: rag | java',
    role VARCHAR(16) NOT NULL COMMENT '角色: user | assistant',
    content MEDIUMTEXT NOT NULL COMMENT '消息内容',
    rewritten_query VARCHAR(512) NULL COMMENT '检索改写词',
    citations_json MEDIUMTEXT NULL COMMENT '引用出处JSON',
    gmt_create DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_rag_conv_session_time (session_key, id),
    KEY idx_rag_conv_user_time (user_id, assistant_type, gmt_create)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='RAG多轮对话持久化表';

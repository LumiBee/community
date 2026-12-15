CREATE TABLE IF NOT EXISTS rag_feedback (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '提交反馈的用户ID',
    conversation_id VARCHAR(64) NULL COMMENT '关联RAG会话ID',
    message_index INT NULL COMMENT '会话消息下标',
    rating VARCHAR(16) NOT NULL COMMENT '反馈评价: up | down',
    comment VARCHAR(512) NULL COMMENT '用户补充说明或Bad Case备注',
    gmt_create DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_rag_feedback_user_time (user_id, gmt_create),
    KEY idx_rag_feedback_rating_time (rating, gmt_create)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='RAG 问答用户反馈与 Bad Case 记录表';

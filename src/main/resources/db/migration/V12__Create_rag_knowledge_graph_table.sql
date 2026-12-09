CREATE TABLE IF NOT EXISTS rag_entity_edges (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL COMMENT '所属用户ID',
    source_entity VARCHAR(128) NOT NULL COMMENT '源技术实体',
    relation VARCHAR(64) NOT NULL COMMENT '关系类型: CAUSES | SOLVES | IMPLEMENTS | CO_OCCURS',
    target_entity VARCHAR(128) NOT NULL COMMENT '目标技术实体',
    source_filename VARCHAR(255) NOT NULL COMMENT '出处文档名称',
    parent_key VARCHAR(128) NULL COMMENT '关联父级切片键',
    weight DOUBLE NOT NULL DEFAULT 1.0 COMMENT '关系边权重',
    gmt_create DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_graph_user_src (user_id, source_entity),
    KEY idx_graph_user_tgt (user_id, target_entity),
    KEY idx_graph_user_doc (user_id, source_filename)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='RAG 轻量知识图谱实体关系表';

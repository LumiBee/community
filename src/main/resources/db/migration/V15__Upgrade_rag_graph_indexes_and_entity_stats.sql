-- 为 rag_entity_edges 增补 doc_type 列并回填，消除检索期的 LIKE '%:article:%' 全表扫描
SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE table_schema = DATABASE() AND table_name = 'rag_entity_edges' AND column_name = 'doc_type') = 0,
    'ALTER TABLE `rag_entity_edges` ADD COLUMN `doc_type` VARCHAR(32) NOT NULL DEFAULT ''upload'' COMMENT ''文档类型: upload | article''',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

UPDATE `rag_entity_edges` SET `doc_type` = 'article' WHERE `parent_key` LIKE '%:article:%' AND `doc_type` = 'upload';

SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE table_schema = DATABASE() AND table_name = 'rag_entity_edges' AND index_name = 'idx_rag_edge_user_src') = 0,
    'ALTER TABLE `rag_entity_edges` ADD KEY `idx_rag_edge_user_src` (`user_id`, `source_entity`, `weight`)',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE table_schema = DATABASE() AND table_name = 'rag_entity_edges' AND index_name = 'idx_rag_edge_user_dst') = 0,
    'ALTER TABLE `rag_entity_edges` ADD KEY `idx_rag_edge_user_dst` (`user_id`, `target_entity`, `weight`)',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE table_schema = DATABASE() AND table_name = 'rag_entity_edges' AND index_name = 'idx_rag_edge_doc_src') = 0,
    'ALTER TABLE `rag_entity_edges` ADD KEY `idx_rag_edge_doc_src` (`doc_type`, `source_entity`, `weight`)',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE table_schema = DATABASE() AND table_name = 'rag_entity_edges' AND index_name = 'idx_rag_edge_doc_dst') = 0,
    'ALTER TABLE `rag_entity_edges` ADD KEY `idx_rag_edge_doc_dst` (`doc_type`, `target_entity`, `weight`)',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE table_schema = DATABASE() AND table_name = 'rag_entity_edges' AND index_name = 'idx_rag_edge_user_file') = 0,
    'ALTER TABLE `rag_entity_edges` ADD KEY `idx_rag_edge_user_file` (`user_id`, `doc_type`, `source_filename`)',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS `rag_entity_stats` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id` BIGINT NOT NULL COMMENT '归属用户ID（社区文档为0）',
    `doc_type` VARCHAR(32) NOT NULL DEFAULT 'upload' COMMENT '文档类型: upload | article',
    `entity` VARCHAR(128) NOT NULL COMMENT '规范化实体名',
    `doc_freq` INT NOT NULL DEFAULT 1 COMMENT '出现该实体的文档数',
    `total_docs` INT NOT NULL DEFAULT 1 COMMENT '对应作用域总文档数快照',
    `gmt_modified` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_rag_entity_stats` (`user_id`, `doc_type`, `entity`),
    KEY `idx_rag_entity_stats_entity` (`entity`, `doc_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='RAG 实体全局文档频次统计表';

-- 为 rag_feedback 增补问题/回答/引用上下文列，支撑 Bad Case 复盘
SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE table_schema = DATABASE() AND table_name = 'rag_feedback' AND column_name = 'query_text') = 0,
    'ALTER TABLE `rag_feedback` ADD COLUMN `query_text` VARCHAR(512) NULL COMMENT ''触发反馈的原始问题'', ADD COLUMN `answer_excerpt` TEXT NULL COMMENT ''回答摘要'', ADD COLUMN `citations_json` TEXT NULL COMMENT ''引用快照JSON''',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

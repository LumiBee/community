-- 1. 清理早期测试遗留表
DROP TABLE IF EXISTS `test_migration`;

-- 2. 修正 user 表时间字段精度并幂等补齐唯一索引
ALTER TABLE `user`
    MODIFY COLUMN `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    MODIFY COLUMN `gmt_modified` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间';

SET @has_dup_name = (SELECT COUNT(*) FROM (SELECT `name` FROM `user` WHERE `name` IS NOT NULL GROUP BY `name` HAVING COUNT(*) > 1) t);
SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE table_schema = DATABASE() AND table_name = 'user' AND index_name = 'uk_user_name') = 0,
    IF(@has_dup_name = 0,
       'ALTER TABLE `user` ADD UNIQUE KEY `uk_user_name` (`name`)',
       IF((SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
           WHERE table_schema = DATABASE() AND table_name = 'user' AND index_name = 'idx_user_name') = 0,
          'ALTER TABLE `user` ADD KEY `idx_user_name` (`name`)',
          'SELECT 1')),
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_dup_email = (SELECT COUNT(*) FROM (SELECT `email` FROM `user` WHERE `email` IS NOT NULL GROUP BY `email` HAVING COUNT(*) > 1) t);
SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE table_schema = DATABASE() AND table_name = 'user' AND index_name = 'uk_user_email') = 0
    AND @has_dup_email = 0,
    'ALTER TABLE `user` ADD UNIQUE KEY `uk_user_email` (`email`)',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_dup_github = (SELECT COUNT(*) FROM (SELECT `github_id` FROM `user` WHERE `github_id` IS NOT NULL GROUP BY `github_id` HAVING COUNT(*) > 1) t);
SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
     WHERE table_schema = DATABASE() AND table_name = 'user' AND index_name = 'uk_user_github_id') = 0
    AND @has_dup_github = 0,
    'ALTER TABLE `user` ADD UNIQUE KEY `uk_user_github_id` (`github_id`)',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 3. articles 增加单调同步版本号与首次发布积分幂等标记
SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE table_schema = DATABASE() AND table_name = 'articles' AND column_name = 'sync_version') = 0,
    'ALTER TABLE `articles` ADD COLUMN `sync_version` BIGINT NOT NULL DEFAULT 1 COMMENT ''外部索引/RAG单调递增版本号''',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE table_schema = DATABASE() AND table_name = 'articles' AND column_name = 'points_awarded') = 0,
    'ALTER TABLE `articles` ADD COLUMN `points_awarded` TINYINT(1) NOT NULL DEFAULT 0 COMMENT ''是否已发放首次发布积分''',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

UPDATE `articles` SET `points_awarded` = 1 WHERE `status` = 'published' AND `points_awarded` = 0;

-- 4. knowledge_documents 增加 synced_version
SET @sql = (SELECT IF(
    (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
     WHERE table_schema = DATABASE() AND table_name = 'knowledge_documents' AND column_name = 'synced_version') = 0,
    'ALTER TABLE `knowledge_documents` ADD COLUMN `synced_version` BIGINT NOT NULL DEFAULT 0 COMMENT ''已同步至向量库的最新版本号''',
    'SELECT 1'
));
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 5. 事务性本地消息表 sync_outbox
CREATE TABLE IF NOT EXISTS `sync_outbox` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `event_id` VARCHAR(64) NOT NULL COMMENT '全局唯一事件ID',
    `aggregate_type` VARCHAR(32) NOT NULL COMMENT '聚合根类型: ARTICLE | KNOWLEDGE_DOC',
    `aggregate_id` BIGINT NOT NULL COMMENT '聚合根业务ID',
    `user_id` BIGINT NOT NULL COMMENT '归属用户ID',
    `target_channel` VARCHAR(32) NOT NULL COMMENT '投递通道: ES_FULLTEXT | RAG_PIPELINE | DELETE_CHUNKS',
    `event_type` VARCHAR(32) NOT NULL COMMENT '事件类型: UPSERT | DELETE',
    `entity_version` BIGINT NOT NULL COMMENT '聚合根单调递增版本号',
    `payload` MEDIUMTEXT NULL COMMENT '可选载荷JSON',
    `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING | PROCESSING | DONE | DEAD',
    `retry_count` INT NOT NULL DEFAULT 0 COMMENT '已重试次数',
    `max_retries` INT NOT NULL DEFAULT 6 COMMENT '最大重试次数',
    `next_retry_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '下次调度时间',
    `locked_by` VARCHAR(64) NULL COMMENT '抢占实例ID',
    `locked_at` DATETIME NULL COMMENT '抢占时间',
    `last_error` VARCHAR(1024) NULL COMMENT '最近错误摘要',
    `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `gmt_modified` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_outbox_event_id` (`event_id`),
    KEY `idx_outbox_poll` (`status`, `next_retry_at`, `id`),
    KEY `idx_outbox_aggregate` (`aggregate_type`, `aggregate_id`, `target_channel`, `entity_version`),
    KEY `idx_outbox_stale_lock` (`status`, `locked_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='事务性本地消息表';

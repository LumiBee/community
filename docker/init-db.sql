-- 数据库初始化脚本
-- 基于所有Flyway迁移文件V1-V50的最终状态

-- 创建用户表
CREATE TABLE IF NOT EXISTS `user` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `name` varchar(50) DEFAULT NULL,
  `token` varchar(36) DEFAULT NULL,
  `bio` varchar(256) DEFAULT NULL,
  `avatar_url` varchar(255) DEFAULT NULL COMMENT '用户头像',
  `email` varchar(255) DEFAULT NULL COMMENT '用户邮箱',
  `password` varchar(255) DEFAULT NULL COMMENT '密码',
  `github_id` varchar(255) DEFAULT NULL,
  `qq_open_id` varchar(255) DEFAULT NULL,
  `background_img_url` varchar(255) DEFAULT NULL COMMENT '背景图片地址',
  `role` ENUM('regular', 'vip', 'admin') NOT NULL DEFAULT 'regular' COMMENT '用户身份',
  `version` int DEFAULT '1',
  `deleted` int DEFAULT '0',
  `gmt_create` date DEFAULT NULL,
  `gmt_modified` date DEFAULT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 创建文章表
CREATE TABLE IF NOT EXISTS `articles` (
  `article_id` int NOT NULL AUTO_INCREMENT,
  `user_id` bigint NOT NULL,
  `title` varchar(255) NOT NULL,
  `slug` varchar(255) UNIQUE NOT NULL,
  `content` mediumtext NOT NULL,
  `excerpt` text,
  `status` ENUM('draft', 'published', 'archived', 'pending_review') NOT NULL DEFAULT 'draft',
  `view_count` int DEFAULT 0,
  `likes` int DEFAULT 0,
  `portfolio_id` int DEFAULT NULL,
  `background_url` varchar(255) DEFAULT NULL,
  `is_featured` boolean DEFAULT false,
  `version` int DEFAULT '1',
  `deleted` int DEFAULT '0',
  `gmt_create` datetime DEFAULT CURRENT_TIMESTAMP,
  `gmt_modified` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`article_id`),
  KEY `idx_user_id` (`user_id`),
  KEY `idx_gmt_create` (`gmt_create`),
  KEY `idx_portfolio_id` (`portfolio_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 创建标签表
CREATE TABLE IF NOT EXISTS `tags` (
  `tag_id` int NOT NULL AUTO_INCREMENT,
  `name` varchar(255) NOT NULL,
  `slug` varchar(255) NOT NULL UNIQUE,
  `gmt_create` datetime NOT NULL,
  `article_count` int NOT NULL DEFAULT 0,
  `version` int NOT NULL DEFAULT 0,
  `deleted` boolean NOT NULL DEFAULT false,
  PRIMARY KEY (`tag_id`),
  UNIQUE KEY `uk_name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 创建文章标签关联表
CREATE TABLE IF NOT EXISTS `article_tags` (
  `article_id` int NOT NULL,
  `tag_id` int NOT NULL,
  PRIMARY KEY (`article_id`,`tag_id`),
  KEY `idx_tag_id` (`tag_id`),
  CONSTRAINT `fk_article_tags_article` FOREIGN KEY (`article_id`) REFERENCES `articles` (`article_id`) ON DELETE CASCADE,
  CONSTRAINT `fk_article_tags_tag` FOREIGN KEY (`tag_id`) REFERENCES `tags` (`tag_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 创建作品集表
CREATE TABLE IF NOT EXISTS `portfolio` (
  `id` int NOT NULL AUTO_INCREMENT,
  `name` varchar(255) NOT NULL,
  `slug` varchar(255) NOT NULL UNIQUE,
  `description` text DEFAULT NULL,
  `cover_img_url` varchar(255) DEFAULT NULL,
  `user_id` bigint DEFAULT NULL,
  `version` int NOT NULL DEFAULT 0,
  `deleted` boolean NOT NULL DEFAULT false,
  `gmt_create` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `gmt_modified` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 创建文章点赞表
CREATE TABLE IF NOT EXISTS `article_likes` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` bigint NOT NULL,
  `article_id` int NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_user_article` (`user_id`,`article_id`),
  KEY `idx_article_id` (`article_id`),
  CONSTRAINT `fk_article_likes_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`),
  CONSTRAINT `fk_article_likes_article` FOREIGN KEY (`article_id`) REFERENCES `articles` (`article_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 创建评论表
CREATE TABLE IF NOT EXISTS `comments` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '评论唯一ID',
  `article_id` int NOT NULL COMMENT '评论所属文章的ID',
  `user_id` bigint NOT NULL COMMENT '发表评论的用户的ID',
  `content` text NOT NULL COMMENT '评论的具体内容',
  `parent_comment_id` bigint DEFAULT NULL COMMENT '回复的父评论ID，顶级评论则为NULL',
  `root_comment_id` bigint DEFAULT NULL COMMENT '该评论所属的顶级评论ID',
  `reply_to_user_id` bigint DEFAULT NULL COMMENT '被回复用户的ID',
  `likes_count` int DEFAULT 0 COMMENT '评论的点赞数量',
  `gmt_create` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '评论创建时间',
  `gmt_modified` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '评论最后修改时间',
  `deleted` int DEFAULT 0 COMMENT '逻辑删除标志，0表示未删除，1表示已删除',
  `version` int DEFAULT 0 COMMENT '乐观锁版本号，用于并发控制',
  PRIMARY KEY (`id`),
  KEY `idx_article_id` (`article_id`),
  KEY `idx_user_id` (`user_id`),
  KEY `idx_parent_comment_id` (`parent_comment_id`),
  KEY `idx_root_comment_id` (`root_comment_id`),
  CONSTRAINT `fk_comment_article` FOREIGN KEY (`article_id`) REFERENCES `articles` (`article_id`) ON DELETE CASCADE,
  CONSTRAINT `fk_comment_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_comment_parent` FOREIGN KEY (`parent_comment_id`) REFERENCES `comments` (`id`) ON DELETE SET NULL,
  CONSTRAINT `fk_comment_reply_to_user` FOREIGN KEY (`reply_to_user_id`) REFERENCES `user` (`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='文章评论表';

-- 创建评论点赞表
CREATE TABLE IF NOT EXISTS `comment_likes` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '点赞记录唯一ID',
  `comment_id` bigint NOT NULL COMMENT '被点赞的评论ID',
  `user_id` bigint NOT NULL COMMENT '点赞用户的ID',
  `gmt_create` datetime DEFAULT CURRENT_TIMESTAMP COMMENT '点赞时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_comment_user_like` (`comment_id`,`user_id`) COMMENT '确保用户对同一评论只能点赞一次',
  KEY `idx_like_user_id` (`user_id`),
  CONSTRAINT `fk_like_comment` FOREIGN KEY (`comment_id`) REFERENCES `comments` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_like_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='评论点赞表';

-- 创建关注表
CREATE TABLE IF NOT EXISTS `following` (
  `user_id` bigint NOT NULL,
  `follower_id` bigint NOT NULL,
  `gmt_create` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`user_id`,`follower_id`),
  KEY `idx_follower_id` (`follower_id`),
  CONSTRAINT `chk_cannot_follow_self` CHECK (`user_id` <> `follower_id`),
  CONSTRAINT `fk_following_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_following_follower` FOREIGN KEY (`follower_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 创建收藏表
CREATE TABLE IF NOT EXISTS `favorites` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `name` varchar(255) NOT NULL,
  `user_id` bigint NOT NULL,
  `is_public` boolean NOT NULL DEFAULT false,
  `gmt_create` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `gmt_modified` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `version` int NOT NULL DEFAULT 0,
  `deleted` int NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  KEY `idx_user_id` (`user_id`),
  CONSTRAINT `fk_favorites_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 创建文章收藏关联表
CREATE TABLE IF NOT EXISTS `article_favorites` (
  `favorite_id` bigint NOT NULL,
  `article_id` int NOT NULL,
  `user_id` bigint NOT NULL,
  PRIMARY KEY (`favorite_id`,`article_id`),
  KEY `idx_user_id` (`user_id`),
  CONSTRAINT `fk_article_favorites_favorite` FOREIGN KEY (`favorite_id`) REFERENCES `favorites` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_article_favorites_article` FOREIGN KEY (`article_id`) REFERENCES `articles` (`article_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 添加外键约束
ALTER TABLE `articles` ADD CONSTRAINT `fk_articles_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`);
ALTER TABLE `articles` ADD CONSTRAINT `fk_articles_portfolio` FOREIGN KEY (`portfolio_id`) REFERENCES `portfolio` (`id`);
ALTER TABLE `portfolio` ADD CONSTRAINT `fk_portfolio_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`);

-- 创建索引优化查询性能
CREATE INDEX `idx_articles_status` ON `articles` (`status`);
CREATE INDEX `idx_articles_is_featured` ON `articles` (`is_featured`);
CREATE INDEX `idx_comments_deleted` ON `comments` (`deleted`);
CREATE INDEX `idx_favorites_deleted` ON `favorites` (`deleted`);
CREATE INDEX `idx_portfolio_deleted` ON `portfolio` (`deleted`);
CREATE INDEX `idx_tags_deleted` ON `tags` (`deleted`);

-- 设置字符集和排序规则
ALTER DATABASE `community` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

-- 补充 V10-V16 扩展表结构（供容器冷启动初始化）
CREATE TABLE IF NOT EXISTS `knowledge_documents` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `user_id` BIGINT NOT NULL,
  `source_name` VARCHAR(255) NOT NULL,
  `doc_type` VARCHAR(32) NOT NULL DEFAULT 'pdf',
  `article_id` INT DEFAULT NULL,
  `chunk_count` INT NOT NULL DEFAULT 0,
  `chunk_ids` MEDIUMTEXT,
  `file_size` BIGINT DEFAULT 0,
  `embedding_model` VARCHAR(128) DEFAULT NULL,
  `splitter_version` VARCHAR(64) DEFAULT NULL,
  `synced_version` BIGINT NOT NULL DEFAULT 0,
  `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `gmt_modified` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_kd_user_type` (`user_id`, `doc_type`),
  KEY `idx_kd_article` (`article_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `rag_parent_chunks` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `parent_key` VARCHAR(191) NOT NULL,
  `user_id` BIGINT NOT NULL,
  `doc_type` VARCHAR(32) NOT NULL DEFAULT 'upload',
  `article_id` INT DEFAULT NULL,
  `source_filename` VARCHAR(255) NOT NULL,
  `section_title` VARCHAR(512) DEFAULT NULL,
  `page_number` INT DEFAULT NULL,
  `chunk_order` INT NOT NULL DEFAULT 0,
  `content` MEDIUMTEXT NOT NULL,
  `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_parent_key` (`parent_key`),
  KEY `idx_rpc_user_source` (`user_id`, `source_filename`, `chunk_order`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `rag_conversation_messages` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `session_key` VARCHAR(191) NOT NULL,
  `user_id` BIGINT NOT NULL,
  `conversation_id` VARCHAR(128) NOT NULL,
  `assistant_type` VARCHAR(32) NOT NULL DEFAULT 'rag',
  `role` VARCHAR(16) NOT NULL,
  `content` MEDIUMTEXT NOT NULL,
  `rewritten_query` VARCHAR(512) DEFAULT NULL,
  `citations_json` TEXT DEFAULT NULL,
  `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_rcm_session` (`session_key`, `id`),
  KEY `idx_rcm_user_type` (`user_id`, `assistant_type`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `rag_entity_edges` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `user_id` BIGINT NOT NULL,
  `source_entity` VARCHAR(128) NOT NULL,
  `relation` VARCHAR(32) NOT NULL,
  `target_entity` VARCHAR(128) NOT NULL,
  `source_filename` VARCHAR(255) NOT NULL,
  `doc_type` VARCHAR(32) NOT NULL DEFAULT 'upload',
  `parent_key` VARCHAR(191) DEFAULT NULL,
  `weight` DOUBLE NOT NULL DEFAULT 1.0,
  `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_rag_edge_user_src` (`user_id`, `source_entity`, `weight`),
  KEY `idx_rag_edge_user_dst` (`user_id`, `target_entity`, `weight`),
  KEY `idx_rag_edge_doc_src` (`doc_type`, `source_entity`, `weight`),
  KEY `idx_rag_edge_doc_dst` (`doc_type`, `target_entity`, `weight`),
  KEY `idx_rag_edge_user_file` (`user_id`, `doc_type`, `source_filename`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `rag_entity_stats` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `user_id` BIGINT NOT NULL,
  `doc_type` VARCHAR(32) NOT NULL DEFAULT 'upload',
  `entity` VARCHAR(128) NOT NULL,
  `doc_freq` INT NOT NULL DEFAULT 1,
  `total_docs` INT NOT NULL DEFAULT 1,
  `gmt_modified` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_rag_entity_stats` (`user_id`, `doc_type`, `entity`),
  KEY `idx_rag_entity_stats_entity` (`entity`, `doc_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `rag_feedback` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `user_id` BIGINT NOT NULL,
  `conversation_id` VARCHAR(128) DEFAULT NULL,
  `message_index` INT DEFAULT NULL,
  `rating` VARCHAR(16) NOT NULL,
  `comment` VARCHAR(512) DEFAULT NULL,
  `query_text` VARCHAR(512) DEFAULT NULL,
  `answer_excerpt` TEXT DEFAULT NULL,
  `citations_json` TEXT DEFAULT NULL,
  `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_rag_fb_user_rating` (`user_id`, `rating`, `gmt_create`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `sync_outbox` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `event_id` VARCHAR(64) NOT NULL,
  `aggregate_type` VARCHAR(32) NOT NULL,
  `aggregate_id` BIGINT NOT NULL,
  `user_id` BIGINT NOT NULL,
  `target_channel` VARCHAR(32) NOT NULL,
  `event_type` VARCHAR(32) NOT NULL,
  `entity_version` BIGINT NOT NULL,
  `payload` MEDIUMTEXT NULL,
  `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  `retry_count` INT NOT NULL DEFAULT 0,
  `max_retries` INT NOT NULL DEFAULT 6,
  `next_retry_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `locked_by` VARCHAR(64) NULL,
  `locked_at` DATETIME NULL,
  `last_error` VARCHAR(1024) NULL,
  `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `gmt_modified` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_outbox_event_id` (`event_id`),
  KEY `idx_outbox_poll` (`status`, `next_retry_at`, `id`),
  KEY `idx_outbox_aggregate` (`aggregate_type`, `aggregate_id`, `target_channel`, `entity_version`),
  KEY `idx_outbox_stale_lock` (`status`, `locked_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `iot_devices` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `device_id` VARCHAR(64) NOT NULL,
  `device_name` VARCHAR(128) NOT NULL,
  `protocol` VARCHAR(32) NOT NULL,
  `status` VARCHAR(24) NOT NULL DEFAULT 'ONLINE',
  `firmware_version` VARCHAR(32) NULL,
  `last_rssi` INT NULL,
  `last_temp_c` DOUBLE NULL,
  `last_humidity_pct` DOUBLE NULL,
  `last_heap_kb` INT NULL,
  `last_crc_error_rate` DOUBLE NULL DEFAULT 0.0,
  `last_packet_loss_pct` DOUBLE NULL DEFAULT 0.0,
  `last_heartbeat_at` DATETIME NULL,
  `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `gmt_modified` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_iot_device_id` (`device_id`),
  KEY `idx_iot_device_status` (`status`, `last_heartbeat_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `iot_telemetry_logs` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `device_id` VARCHAR(64) NOT NULL,
  `protocol` VARCHAR(32) NOT NULL,
  `temperature_c` DOUBLE NULL,
  `humidity_pct` DOUBLE NULL,
  `rssi_dbm` INT NULL,
  `free_heap_kb` INT NULL,
  `crc_error_rate` DOUBLE NULL DEFAULT 0.0,
  `packet_loss_pct` DOUBLE NULL DEFAULT 0.0,
  `reconnect_count` INT NULL DEFAULT 0,
  `raw_frame_hex` VARCHAR(512) NULL,
  `recorded_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_iot_tel_device_time` (`device_id`, `recorded_at`),
  KEY `idx_iot_tel_recorded_at` (`recorded_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `iot_fault_events` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `device_id` VARCHAR(64) NOT NULL,
  `fault_type` VARCHAR(48) NOT NULL,
  `severity` VARCHAR(16) NOT NULL DEFAULT 'WARN',
  `summary` VARCHAR(256) NOT NULL,
  `raw_frame_hex` VARCHAR(1024) NULL,
  `diagnostic_json` TEXT NULL,
  `suggested_rag_query` VARCHAR(256) NULL,
  `ai_diagnosis` MEDIUMTEXT NULL,
  `status` VARCHAR(24) NOT NULL DEFAULT 'OPEN',
  `published_article_id` INT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `resolved_at` DATETIME NULL,
  PRIMARY KEY (`id`),
  KEY `idx_iot_fault_device_status` (`device_id`, `status`, `created_at`),
  KEY `idx_iot_fault_type` (`fault_type`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

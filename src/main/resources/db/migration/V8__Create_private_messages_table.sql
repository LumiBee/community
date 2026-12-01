CREATE TABLE IF NOT EXISTS private_messages (
  `id` bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  `sender_id` bigint NOT NULL COMMENT '发送者用户ID',
  `receiver_id` bigint NOT NULL COMMENT '接收者用户ID',
  `content` text NOT NULL COMMENT '消息内容',
  `is_read` tinyint(1) NOT NULL DEFAULT 0 COMMENT '是否已读 (0: 未读, 1: 已读)',
  `gmt_create` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发送时间',
  `deleted` tinyint(1) NOT NULL DEFAULT 0 COMMENT '逻辑删除标记',
  INDEX `idx_pm_pair_time` (`sender_id`, `receiver_id`, `gmt_create`),
  INDEX `idx_pm_receiver_read` (`receiver_id`, `is_read`, `deleted`),
  CONSTRAINT `fk_pm_sender` FOREIGN KEY (`sender_id`) REFERENCES `user` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_pm_receiver` FOREIGN KEY (`receiver_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户站内私信表';

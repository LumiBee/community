CREATE TABLE IF NOT EXISTS `iot_devices` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `device_id` VARCHAR(64) NOT NULL COMMENT '设备唯一标识',
    `device_name` VARCHAR(128) NOT NULL COMMENT '设备显示名称',
    `protocol` VARCHAR(32) NOT NULL COMMENT '接入协议: MODBUS_RTU | MQTT | COAP',
    `status` VARCHAR(24) NOT NULL DEFAULT 'ONLINE' COMMENT '在线状态: ONLINE | OFFLINE | FAULT',
    `firmware_version` VARCHAR(32) NULL COMMENT '固件版本',
    `last_rssi` INT NULL COMMENT '最近信号强度 dBm',
    `last_temp_c` DOUBLE NULL COMMENT '最近温度 ℃',
    `last_humidity_pct` DOUBLE NULL COMMENT '最近湿度 %',
    `last_heap_kb` INT NULL COMMENT '最近可用堆内存 KB',
    `last_crc_error_rate` DOUBLE NULL DEFAULT 0.0 COMMENT '最近CRC错误率',
    `last_packet_loss_pct` DOUBLE NULL DEFAULT 0.0 COMMENT '最近丢包率 %',
    `last_heartbeat_at` DATETIME NULL COMMENT '最近心跳时间',
    `gmt_create` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `gmt_modified` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_iot_device_id` (`device_id`),
    KEY `idx_iot_device_status` (`status`, `last_heartbeat_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='物联网边缘设备台账表';

CREATE TABLE IF NOT EXISTS `iot_telemetry_logs` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `device_id` VARCHAR(64) NOT NULL COMMENT '设备唯一标识',
    `protocol` VARCHAR(32) NOT NULL COMMENT '协议类型',
    `temperature_c` DOUBLE NULL COMMENT '温度 ℃',
    `humidity_pct` DOUBLE NULL COMMENT '湿度 %',
    `rssi_dbm` INT NULL COMMENT '信号强度 dBm',
    `free_heap_kb` INT NULL COMMENT '可用堆内存 KB',
    `crc_error_rate` DOUBLE NULL DEFAULT 0.0 COMMENT 'CRC校验错误率',
    `packet_loss_pct` DOUBLE NULL DEFAULT 0.0 COMMENT '丢包率 %',
    `reconnect_count` INT NULL DEFAULT 0 COMMENT '窗口内重连次数',
    `raw_frame_hex` VARCHAR(512) NULL COMMENT '原始报文十六进制快照',
    `recorded_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '采集时间',
    PRIMARY KEY (`id`),
    KEY `idx_iot_tel_device_time` (`device_id`, `recorded_at`),
    KEY `idx_iot_tel_recorded_at` (`recorded_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='物联网设备遥测时序日志表';

CREATE TABLE IF NOT EXISTS `iot_fault_events` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `device_id` VARCHAR(64) NOT NULL COMMENT '设备唯一标识',
    `fault_type` VARCHAR(48) NOT NULL COMMENT '故障类型: RS485_CRC | ESP32_RECONNECT_STORM | COAP_PACKET_LOSS | SENSOR_ANOMALY',
    `severity` VARCHAR(16) NOT NULL DEFAULT 'WARN' COMMENT '级别: WARN | CRITICAL',
    `summary` VARCHAR(256) NOT NULL COMMENT '故障摘要',
    `raw_frame_hex` VARCHAR(1024) NULL COMMENT '异常报文或负载快照',
    `diagnostic_json` TEXT NULL COMMENT '结构化协议诊断结果JSON',
    `suggested_rag_query` VARCHAR(256) NULL COMMENT '建议联动的RAG检索词',
    `ai_diagnosis` MEDIUMTEXT NULL COMMENT 'RAG流式诊断报告',
    `status` VARCHAR(24) NOT NULL DEFAULT 'OPEN' COMMENT '状态: OPEN | DIAGNOSED | PUBLISHED | RESOLVED',
    `published_article_id` INT NULL COMMENT '沉淀后的社区文章ID',
    `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间',
    `resolved_at` DATETIME NULL COMMENT '解决时间',
    PRIMARY KEY (`id`),
    KEY `idx_iot_fault_device_status` (`device_id`, `status`, `created_at`),
    KEY `idx_iot_fault_type` (`fault_type`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='物联网边缘故障事件与AI诊断工单表';

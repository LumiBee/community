# IoT 设备 OTA 差分升级与 AB 分区回滚设计

工业物联网设备长期无人值守，一次失败的固件升级（OTA）可能导致整批 STM32 或 ESP32 节点变砖。通过双分区（A/B Slot）+ Bootloader 试运行确认 + 签名校验 + 断点续传，可在断电与弱网环境下保障升级可逆。

## 1. 典型 4 MB Flash 分区表规划（ESP32 示例）

| 分区名称 | 类型/子类型 | 起始偏移 | 大小 | 说明 |
| --- | --- | --- | --- | --- |
| `nvs` | data / nvs | `0x009000` | 24 KB | Wi-Fi/MQTT 凭证与运行时配置 |
| `otadata` | data / ota | `0x00F000` | 8 KB | 记录当前启动分区与回滚标志 |
| `phy_init` | data / phy | `0x011000` | 4 KB | 射频校准参数 |
| `ota_0` | app / ota_0 | `0x020000` | 1.5 MB | 槽位 A 固件镜像 |
| `ota_1` | app / ota_1 | `0x1A0000` | 1.5 MB | 槽位 B 固件镜像 |
| `spiffs` | data / spiffs | `0x320000` | 896 KB | 离线日志与 RingBuffer 缓存 |

## 2. OTA 状态与常见错误码

| 状态/错误码 | 含义 | 触发原因 | 处置方式 |
| --- | --- | --- | --- |
| `ESP_ERR_OTA_VALIDATE_FAILED` | 新镜像校验失败 | Flash 写入位翻转、CRC 或 ECDSA 验签失败 | 保留原分区并上报失败日志至云端 |
| `ESP_ERR_OTA_ROLLBACK_FAILED` | 回滚检查异常 | 新固件未在自检窗口调用确认 API | 缩短自检链路，确认 MQTT 连通即标记 valid |
| 差分包解压 OOM | `bsdiff`/`lzma` 窗口过大 | 堆内存不足（RAM < 64 KB） | 改为固定 4 KB 块流式还原（`heatshrink`/分片） |
| 升级后无法连接 Broker | 新固件配置结构变更 | NVS 键值不兼容 | 在 NVS 头部维护结构版本号并执行迁移 |

## 3. 安全与弱网下载规范

1. 下行固件 URL 采用临时签名 HTTPS 或 CoAP Block2 分块（每块 512~1024 字节），支持 `Range` 断点续传与下载限速。
2. 写入非活动分区后必须同时核对 SHA-256 摘要与非对称签名（ECDSA P-256 或 Ed25519），验签通过后再更新 `otadata` 并重启。
3. 新固件启动后须完成 **传感器自检 + MQTT 建连 + 喂狗** 三个步骤再调用 `esp_ota_mark_app_valid_cancel_rollback()`；若重启 3 次仍失败，Bootloader 自动回退至上一稳定分区。

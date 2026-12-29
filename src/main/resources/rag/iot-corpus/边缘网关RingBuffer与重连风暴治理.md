# 边缘网关 RingBuffer 与重连风暴治理

## 离线断网缓存与 RingBuffer 设计

在 Wi-Fi/4G 波动环境下，边缘网关应在本地 SRAM 或 LittleFS 维护固定容量的环形缓冲区（RingBuffer），按 FIFO 写入带单调递增序号与 UTC 时间戳的遥测帧。

- 缓冲区满时按业务策略选择覆盖最旧高频采样或单独保留高优先级故障告警事件。
- 网络恢复后以限流批处理方式（例如每 200ms 补传 5 条）排空积压队列，防止瞬间挤爆 Broker 接收窗口。

## MQTT 重连风暴与堆内存防护

- **指数退避 + 随机抖动**：重连间隔按 $d_k = \min(d_{\max}, d_0 \cdot 2^k) \cdot (1 + \mathcal{U}(-0.2, 0.2))$ 计算（典型 $d_0=2s, d_{\max}=60s$），避免基站恢复瞬间成千上万节点同步发起 TLS 握手。
- **ESP32 堆内存告警阈值**：当 `esp_get_free_heap_size()` 低于 40KB 时暂停非关键日志与 TLS 频繁重连；低于 24KB 时需排查未释放的 MQTT payload/JSON 对象与任务栈泄漏。
- **会话与遗嘱消息**：固定 `ClientId` 并配置 `cleanSession=false`（MQTT 5.0 中设置 `Session Expiry Interval`），同时注册 LWT 遗嘱主题以便云端在 `1.5 * KeepAlive` 后准确感知离线。

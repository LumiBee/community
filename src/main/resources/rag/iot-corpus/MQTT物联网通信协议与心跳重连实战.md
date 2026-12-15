# MQTT 物联网通信协议与心跳重连实战

## 1. MQTT 服务质量等级（QoS）机制

MQTT 基于 TCP 长连接与发布/订阅（Publish/Subscribe）解耦设备与云端业务，通过 QoS 0、QoS 1 与 QoS 2 满足不同可靠性的物联网遥测与控制指令传输需求。

### 1.1 QoS 0（最多一次）
发送端发出 `PUBLISH` 报文后不等待 Broker 确认，也不进行本地重传，适合温湿度高频周期上报等允许偶发丢包的低功耗传感场景。

### 1.2 QoS 1（至少一次）
发送端在发出 `PUBLISH` 后必须将其暂存至本地重传队列，直到收到对端返回的 `PUBACK` 确认报文后才删除缓存；若在超时窗口内未收到 `PUBACK`，发送端会置位 `DUP=1` 重新发送报文。因此 QoS 1 可保证消息必达，但网络闪断时可能出现重复投递，业务消费端需配合报文 ID 或时间戳做幂等去重。

### 1.3 QoS 2（恰好一次）
QoS 2 通过 `PUBLISH -> PUBREC -> PUBREL -> PUBCOMP` 四步握手确保报文在发送端与接收端之间仅交付一次，适用于远程继电器分合闸、固件配置下发等严禁重复执行的控制指令，但交互往返开销显著高于 QoS 1。

## 2. KeepAlive 心跳机制与 Clean Session 持久会话

### 2.1 KeepAlive 心跳与 1.5 倍超时判定
客户端在 `CONNECT` 报文中携带 `KeepAlive`（单位：秒，物联网工程常用 30s~60s）。当网络空闲无业务报文收发时，设备必须主动发送 `PINGREQ` 心跳包，Broker 回复 `PINGRESP`。若 Broker 在 `1.5 * KeepAlive` 秒内未收到任何来自客户端的控制报文，则判定设备已异常掉线，立即关闭 TCP 连接并触发该客户端预先注册的遗嘱消息（LWT）。

### 2.2 Clean Session 与离线消息补发
当终端以 `Clean Session = 0`（MQTT 5.0 对应 `Clean Start = 0` 且设置 `Session Expiry Interval > 0`）重连并使用固定 `ClientId` 时，Broker 会保留其订阅关系及离线期间的 QoS 1/2 待发消息，在设备重连后自动恢复投递。

## 3. 遗嘱消息（LWT）与弱网指数退避断线重连

### 3.1 遗嘱消息（Last Will and Testament）
设备在建立连接时可在 `CONNECT` 报文中预设遗嘱主题（如 `devices/{id}/status`）、遗嘱载荷（`offline`）与保留标志 `Retain=1`。一旦设备因断电或信号盲区发生非正常断开（未发送 `DISCONNECT` 报文），Broker 在心跳超时后自动向状态主题广播 `offline`，使监控平台与边缘网关实时感知节点失联并触发告警。

### 3.2 指数退避断线重连与本地队列续传
在蜂窝网络或工业现场弱网环境中，若所有设备掉线后固定间隔同时重连，极易引发 Broker 瞬时“重连风暴”。工程实践采用**带随机抖动的指数退避重连**策略，并配合本地环形缓存队列在断网期间暂存待发数据：

```c
int backoff_ms = 1000;
const int max_backoff_ms = 60000;

void mqtt_reconnect_loop(void) {
    while (!mqtt_is_connected()) {
        if (mqtt_connect_with_lwt("devices/gw-01/status", "offline") == 0) {
            mqtt_publish("devices/gw-01/status", "online", QOS1, RETAIN);
            flush_local_ring_buffer_fifo();
            backoff_ms = 1000;
            break;
        }
        int jitter = esp_random() % 500;
        vTaskDelay(pdMS_TO_TICKS(backoff_ms + jitter));
        backoff_ms = (backoff_ms * 2 > max_backoff_ms) ? max_backoff_ms : backoff_ms * 2;
    }
}
```

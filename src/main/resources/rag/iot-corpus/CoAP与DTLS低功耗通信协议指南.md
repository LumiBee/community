# CoAP 与 DTLS 低功耗通信协议指南

## 固定头部与报文类型

CoAP（RFC 7252）基于 UDP 运行，适用于受限节点与低功耗广域网。固定头部为 4 字节。

| 位域 | 长度 | 说明 |
| --- | --- | --- |
| Ver | 2 bit | 协议版本号，固定为 1 |
| T | 2 bit | 报文类型：0=CON、1=NON、2=ACK、3=RST |
| TKL | 4 bit | Token 长度，范围 0~8 字节，超过 8 为非法帧 |
| Code | 8 bit | 高 3 位类码 + 低 5 位细码，如 0.01 GET、2.05 Content |
| Message ID | 16 bit | 用于 CON/ACK 去重与匹配 |

## CON 重传与 UDP 丢包治理

- 默认参数：`ACK_TIMEOUT=2s`，`ACK_RANDOM_FACTOR=1.5`，`MAX_RETRANSMIT=4`，累计最长退避约 93s。
- 丢包率高于 15% 时优先检查：路径 MTU 是否小于 1280 字节避免 IP 分片、NAT 映射老化时间是否短于 Observe 心跳周期、以及 DTLS 会话重协商频率。
- 大载荷（如固件分片或配置快照）应启用 RFC 7959 Block-wise 分块传输（Block1/Block2，典型块大小 64~512 字节）。

## DTLS 1.2 安全接入要点

- 使用 PSK 或 ECC 证书建立安全信道，启用 Connection ID（RFC 9146）应对 NB-IoT 基站切换导致的 IP/端口漂移。
- 接收端收到无法识别的 Message ID 时返回 `RST` 复位帧，发送端应清理重传队列并重新握手或重建 Observe 订阅。

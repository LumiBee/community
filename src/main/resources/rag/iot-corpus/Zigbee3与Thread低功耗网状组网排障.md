# Zigbee 3.0 与 Thread 低功耗网状组网排障

Zigbee 3.0 与 Thread 均基于 IEEE 802.15.4 2.4 GHz 物理层，广泛用于楼宇传感器网与边缘网关汇聚。两者共享 2.4 GHz 频段，易与 Wi-Fi 信道冲突并引发父子失联、路由环路和电池节点快速掉电。

## 1. 协议特征与信道规划

| 对比项 | Zigbee 3.0 | Thread (OpenThread) | 工程选型建议 |
| --- | --- | --- | --- |
| 网络层 | Zigbee PRO (非 IP) | 6LoWPAN + IPv6 | 直连 CoAP/IP 生态优先 Thread |
| 安全密钥 | TC Link Key + Install Code | Commissioner + AES-128-CCM | 禁止出厂默认公开 Trust Center 密钥 |
| 推荐无重叠信道 | 11 / 15 / 20 / 25 | 11 / 15 / 20 / 25 | 避开 Wi-Fi 1/6/11 主瓣能量区 |
| 节点角色 | Coordinator / Router / ZED | Leader / Router / SED | Router 必须常供电保障网状转发 |

## 2. 常见组网故障诊断表

| 故障现象 | 根因定位 | 抓包/日志线索 | 处理方案 |
| --- | --- | --- | --- |
| 入网 1 分钟内离网 | 安全策略拒绝或 Install Code 不匹配 | `Leave Request` 且 `rejoin=0` | 在网关重新授权 `Permit Join` 并核对 EUI-64 |
| 多跳终端延迟 > 3 s | Wi-Fi 同频干扰或单父节点过载 | `LQI < 80`，MAC 层连续重传 | 切换至信道 25 并增加常供电 Router 节点 |
| SED/ZED 电池数周耗尽 | `Poll Rate` 过密或频繁 Orphan Scan | 父节点掉电导致每秒扫描信道 | 拉长长轮询周期至 30~60 s，退避重连 |
| MQTT 桥接消息乱序 | 网关重发旧 seq 帧或未去重 | `APS Counter` 重复出现 | 在边缘网关按 `(IEEE, cluster, seq)` 做滑窗去重 |

## 3. 排查清单

1. 现场部署前使用频谱仪或 `iwlist` 扫描周边 Wi-Fi 占用，优先把 2.4 GHz Wi-Fi 固定在信道 1/6，将 Zigbee/Thread 固定在信道 25（2475 MHz）。
2. 当网关接入 MQTT Broker 上报拓扑状态时，区分终端“心跳超时离线”与网关自身 LWT 离线，避免触发误报风暴。

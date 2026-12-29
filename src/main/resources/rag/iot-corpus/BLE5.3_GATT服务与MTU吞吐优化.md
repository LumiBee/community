# BLE 5.3 GATT 服务与 MTU 吞吐优化

## ATT MTU 与连接参数

BLE 默认 ATT MTU 为 23 字节（单次通知有效载荷仅 20 字节）。通过 `Exchange MTU Request` 协商至 247 字节并开启 DLE（Data Length Extension）后，单包有效载荷可提升至 244 字节。

| 参数 | 典型范围 | 权衡说明 |
| --- | --- | --- |
| Connection Interval | 7.5ms~4s | 越短延迟越低，但功耗越高 |
| Slave Latency | 0~499 | 允许从机跳过若干空连接事件省电 |
| Supervision Timeout | 100ms~32s | 须大于 `(1 + Latency) * Interval * 2` |

## 断连错误码排查

- `0x08`（Connection Timeout）：射频遮挡、天线阻抗失配或超时参数过紧。
- `0x13`（Remote User Terminated）：手机端系统后台回收或应用主动断开。
- 固件配网场景应采用 Notify（无确认）分块传输日志，关键配置写操作采用 Indication/Write With Response 确保可靠到达。

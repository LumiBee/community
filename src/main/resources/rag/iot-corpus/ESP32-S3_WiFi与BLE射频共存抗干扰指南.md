# ESP32-S3 Wi-Fi 与 BLE 射频共存抗干扰指南

ESP32-S3 单芯片同时集成 2.4 GHz Wi-Fi 与 BLE 5.0 射频，二者共用同一颗天线与前端电路。在 MQTT 遥测上报叠加 BLE 配网/GATT 广播场景下，时分复用仲裁不当会导致频繁断连、吞吐腰斩与电源峰值跌落。

## 1. 共存仲裁与典型参数

| 参数 | 推荐取值 | 影响维度 | 备注 |
| --- | --- | --- | --- |
| `CONFIG_SW_COEXIST_ENABLE` | `y` | 软仲裁开关 | 开启 Wi-Fi/BLE 共享天线调度 |
| BLE 广播间隔 | 100~300 ms | 射频抢占率 | 过短（20 ms）会大幅挤压 Wi-Fi TCP ACK |
| BLE MTU 协商 | 247 字节 | 单包吞吐 | 减少连接事件频次，降低共存冲突 |
| Wi-Fi PS 模式 | `WIFI_PS_MIN_MODEM` | 功耗与稳定性 | 开启 BLE 共存时禁止设为 `WIFI_PS_NONE` |
| DTIM 周期 | 1~3 | 下行延迟 | 过大会增加 MQTT Keep-Alive 超时风险 |

## 2. 常见射频干扰症状表

| 现象 | 可能根因 | 观测特征 | 优化措施 |
| --- | --- | --- | --- |
| `WIFI_REASON_BEACON_TIMEOUT` | BLE 连续扫描占满空口 | RSSI 正常但 TCP RTT 突增至 >1 s | 将 BLE 扫描窗口压缩至占空比 ≤20% |
| BLE GATT 断开（Reason `0x08`） | 连接监督超时，Wi-Fi 发射占优 | `Supervision Timeout` 过短 | 放宽监督超时至 4000~6000 ms |
| 发射瞬间 MCU 欠压复位 | 3.3 V LDO 瞬态电流不足 | 串口打印 `Brownout detector` | 改用 ≥800 mA DC-DC 并在射频端并 100 μF 钽电容 |
| 吞吐低于理论值 30% | 天线净空不足或金属壳屏蔽 | `rssi < -82 dBm` 且重传率高 | 保证 PCB 天线区 ≥15 mm 净空并引出 IPEX 外置天线 |

## 3. 联动排障流程

1. 现场开启 `esp_wifi_set_ps(WIFI_PS_MIN_MODEM)` 并通过 `esp_coex_preference_set` 在配网阶段设为 `BLE` 优先、正常上报阶段切为 `BALANCE` 或 `WIFI` 优先。
2. 抓包确认 MQTT `PINGREQ/PINGRESP` 间隔与 TCP 重传率；若出现周期性掉线，结合电源纹波与自由堆水位（`esp_get_free_heap_size`）排查内存碎片。

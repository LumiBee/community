# NB-IoT PSM 与 eDRX 低功耗附着排障手册

NB-IoT 模组（如 BC26/BC95/WH-NB71）面向电池供电的长周期遥测终端，依赖 PSM（Power Saving Mode）与 eDRX（Extended Discontinuous Reception）实现微安级休眠。现场常见问题是模组无法进入 PSM、下行 CoAP/MQTT 指令丢失以及网络附着耗尽电量。

## 1. 关键 AT 指令与定时器参数

| AT 指令 | 关键参数 | 作用 | 排障注意点 |
| --- | --- | --- | --- |
| `AT+CFUN=1` | 功能模式 | 开启射频协议栈 | 异常时先 `AT+CFUN=0` 再软重启 |
| `AT+CGATT?` | 0 / 1 | 查询 PS 域附着状态 | 长时间为 0 需查 `CSQ/CESQ` 与 SIM 卡状态 |
| `AT+CPSMS=1,,,T3412,T3324` | 二进制编码串 | 申请 PSM 周期与 Active 窗口 | 最终生效值以基站下发的 `CEREG` 返回为准 |
| `AT+CEDRXS=1,5,eDRX` | 周期编码 | 配置 eDRX 寻呼窗口 | 与 PSM 叠加时需保证业务上报间隔大于窗口 |
| `AT+QCFG="wakeupenable"` | 0 / 1 | 配置 UART/PSM_EINT 唤醒 | 避免悬空引脚误唤醒造成 mA 级漏电 |

## 2. 常见附着与休眠故障表

| 现象 | 典型原因 | 诊断指标 | 修复措施 |
| --- | --- | --- | --- |
| 休眠电流 > 500 μA | 串口电平倒灌或未进 PSM | 串口 TX/RX 处于高电平供电状态 | 模组睡前将 MCU UART 切换为模拟输入 |
| 上报后立即收不到下行 | `T3324` 过短或云端未缓存 | CoAP `CON` 重传超时 | 将 `T3324` 设在 10~20 s，下行采用平台队列下发 |
| `CEREG: 0,3`（拒绝注册） | APN 错误、欠费、频段锁定 | `AT+CGDCONT?` 与 `AT+QBAND?` | 核对运营商 Band 5/8 与物联卡专用 APN |
| 电池数周耗尽 | 弱信号区反复搜网失败 | `ECL=2` 且 `RSRP < -118 dBm` | 引入搜网退避策略，单日失败 3 次即拉长周期 |

## 3. 与 CoAP/DTLS 联动实践

1. 为降低握手报文开销，优先启用 CoAP + DTLS Connection ID 或会话恢复（Session Resumption），避免每次从 PSM 唤醒都重做完整证书握手。
2. 业务端使用 JSON 或 CBOR 紧凑编码，确保单包 payload 小于运营商 MTU（推荐 ≤ 512 字节），减少分片重传概率。

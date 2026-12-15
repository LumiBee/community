# ESP32 与 STM32 低功耗边缘网关数据采集设计

## 1. ESP32 深度睡眠（Deep-Sleep）微安级低功耗设计

对于电池供电的野外温湿度、土壤墒情或智能抄表节点，持续开启 Wi-Fi/BLE 射频会导致数十毫安级功耗。工程中通常采用 ESP32 的 `Deep-Sleep` 模式：仅保留 RTC 控制器与 RTC 慢速内存供电，关闭 CPU、主 SRAM 与射频基带，将待机电流压低至 **10~20 μA** 量级。

### 1.1 定时器唤醒与 RTC GPIO 外部中断唤醒
ESP32 支持通过 `esp_sleep_enable_timer_wakeup()` 配置周期性定时采集，也可通过 `esp_sleep_enable_ext0_wakeup()` 绑定 RTC GPIO 引脚实现门磁、震动传感器触发的外部中断唤醒，在采集上报完成后立即重新进入休眠：

```c
#include "esp_sleep.h"

void enter_low_power_cycle(uint64_t sleep_seconds) {
    // 配置定时唤醒与 RTC GPIO33 高电平外部中断唤醒
    esp_sleep_enable_timer_wakeup(sleep_seconds * 1000000ULL);
    esp_sleep_enable_ext0_wakeup(GPIO_NUM_33, 1);
    esp_deep_sleep_start();
}
```

## 2. STM32 基于 Modbus-RTU RS485 的传感器数据采集

工业现场常见电表、水质、温压变送器多采用 RS485 物理层与 Modbus-RTU 主从轮询协议。STM32 通过 USART 外设配合 MAX485 收发方向控制引脚（`DE/RE`）实现半双工总线通信。

### 2.1 功能码 0x03 读取保持寄存器与 CRC16 校验
STM32 主站发送 8 字节请求帧：`[从站地址(1B)] [功能码 0x03(1B)] [起始寄存器高/低字节(2B)] [寄存器数量高/低字节(2B)] [CRC16 低/高字节(2B)]`。所有请求与应答帧均须经过 **Modbus CRC16**（多项式 `0xA001`，初始值 `0xFFFF`，低字节在前、高字节在后）校验，防止工业电磁干扰导致的数据畸变。

```c
uint16_t modbus_crc16(const uint8_t *buf, uint16_t len) {
    uint16_t crc = 0xFFFF;
    for (uint16_t i = 0; i < len; i++) {
        crc ^= buf[i];
        for (uint8_t j = 0; j < 8; j++) {
            crc = (crc & 0x0001) ? ((crc >> 1) ^ 0xA001) : (crc >> 1);
        }
    }
    return crc;
}
```

## 3. 受限物联网终端下 CoAP 与 MQTT 协议对比

| 对比维度 | CoAP（Constrained Application Protocol） | MQTT（Message Queuing Telemetry Transport） |
| --- | --- | --- |
| 传输层协议 | 基于 UDP（无连接，报文头仅 4 字节） | 基于 TCP（面向连接，需维持长连接心跳） |
| 通信模型 | 类 HTTP 的请求/响应模型（GET/POST/PUT/DELETE + Observe） | 发布/订阅（Pub/Sub）解耦模型，依赖 Broker 转发 |
| 可靠性机制 | 应用层 Confirmable（CON）重传与 Non-confirmable（NON） | 协议内建 QoS 0 / 1 / 2 与 KeepAlive + LWT |
| 典型适用场景 | 极度受限休眠终端（NB-IoT、LoRa 网关局域发现） | 持续在线网关、高频遥测上报与双向云边控制 |

## 4. 边缘计算网关断网本地缓存与 MQTT 续传协同

在“STM32 传感器采集终端 + 边缘计算网关 + 云端平台”三层物联网架构中，边缘网关通过 RS485 Modbus-RTU 周期轮询 STM32 采集节点，完成工程量纲转换与异常阈值过滤后，再通过 MQTT QoS 1 上报云端。当广域网链路中断时，网关将未能收到 `PUBACK` 的遥测数据写入本地环形持久化缓存（Flash/SQLite FIFO 队列），并在触发指数退避重连成功后优先按序续传积压数据，从而避免弱网丢数并缓解上行拥塞。

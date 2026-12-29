# FreeRTOS 任务调度与栈溢出诊断

## 常见故障现象与原因

| 错误码 | 现象 | 常见根因 |
| --- | --- | --- |
| HardFault | PC 指针跳转到非法地址 | 空指针解引用、栈越界覆盖函数返回地址 |
| StackOverflow | 触发 vApplicationStackOverflowHook | 任务内定义大数组或递归解析 JSON |
| HeapExhausted | pvPortMalloc 返回 NULL | 频繁动态分配碎片化或未释放 MQTT 报文缓冲 |

## 栈水位监控与队列解耦

- 启用 `configCHECK_FOR_STACK_OVERFLOW=2`，定期通过 `uxTaskGetStackHighWaterMark` 输出各任务最小剩余栈空间；低于 128 字时需立即扩容。
- 串口中断 ISR 内仅使用 `xQueueSendFromISR` / `xStreamBufferSendFromISR` 投递数据，严禁调用阻塞 API 或 `printf`。
- 共享外设（如 I2C 总线与 SPI Flash）使用带优先级继承的互斥信号量（`xSemaphoreCreateMutex`）防止优先级反转。

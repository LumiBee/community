package com.lumibee.hive.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 物联网工程协议与总线排障工具：
 * 1. Modbus-RTU 十六进制报文解析与 CRC-16/MODBUS（0xA001）精确校验
 * 2. MQTT 主题通配符（+/ # / $SYS）匹配验证与 KeepAlive / QoS / CleanSession 断线诊断
 */
public class IotProtocolDiagnosticTool {

    private static final Map<Integer, String> FUNCTION_NAMES = Map.of(
            0x01, "读线圈状态 (Read Coils)",
            0x02, "读离散量输入 (Read Discrete Inputs)",
            0x03, "读保持寄存器 (Read Holding Registers)",
            0x04, "读输入寄存器 (Read Input Registers)",
            0x05, "写单个线圈 (Write Single Coil)",
            0x06, "写单个保持寄存器 (Write Single Register)",
            0x0F, "写多个线圈 (Write Multiple Coils)",
            0x10, "写多个保持寄存器 (Write Multiple Registers)"
    );

    private static final Map<Integer, String> EXCEPTION_CODES = Map.of(
            0x01, "非法功能码 (Illegal Function)：从站不支持该功能码",
            0x02, "非法数据地址 (Illegal Data Address)：寄存器起始地址或读取数量越界",
            0x03, "非法数据值 (Illegal Data Value)：写入值超出允许范围或帧长度不匹配",
            0x04, "从站设备故障 (Server Device Failure)：传感器/执行器内部异常",
            0x06, "从站设备忙 (Server Device Busy)：请增大轮询间隔后重试"
    );

    @Tool(description = "Decode and verify a Modbus-RTU hexadecimal frame (including Slave ID, Function Code, Register/Payload fields, and CRC-16/MODBUS 0xA001 checksum verification). Use this whenever debugging RS-485/Modbus-RTU frames or CRC16 errors.")
    public String diagnoseModbusRtuFrame(
            @ToolParam(description = "Modbus-RTU frame in hex string, e.g. '01 03 00 00 00 02 C4 0B'") String hexFrame) {
        if (hexFrame == null || hexFrame.isBlank()) {
            return "Modbus-RTU 报文不能为空，请提供十六进制字节串。";
        }
        byte[] bytes;
        try {
            bytes = parseHexBytes(hexFrame);
        } catch (IllegalArgumentException e) {
            return "十六进制报文解析失败：" + e.getMessage();
        }
        if (bytes.length < 4) {
            return "Modbus-RTU 帧长度不足（至少需 4 字节：地址 + 功能码 + 2 字节 CRC16），当前仅 " + bytes.length + " 字节。";
        }

        int payloadLen = bytes.length - 2;
        int expectedCrc = computeModbusCrc16(bytes, payloadLen);
        int expectedLo = expectedCrc & 0xFF;
        int expectedHi = (expectedCrc >>> 8) & 0xFF;
        int actualLo = bytes[payloadLen] & 0xFF;
        int actualHi = bytes[payloadLen + 1] & 0xFF;
        boolean crcValid = (expectedLo == actualLo && expectedHi == actualHi);

        int slaveId = bytes[0] & 0xFF;
        int funcCode = bytes[1] & 0xFF;
        boolean isException = (funcCode & 0x80) != 0;
        int baseFunc = funcCode & 0x7F;
        String funcDesc = FUNCTION_NAMES.getOrDefault(baseFunc, "未知功能码");

        StringBuilder sb = new StringBuilder();
        sb.append("### Modbus-RTU 报文诊断报告\n");
        sb.append("- **原始字节数**: ").append(bytes.length).append(" 字节\n");
        sb.append("- **从站地址 (Slave ID)**: `0x").append(String.format("%02X", slaveId))
                .append("` (十进制 ").append(slaveId).append(")\n");
        sb.append("- **功能码 (Function Code)**: `0x").append(String.format("%02X", funcCode))
                .append("` — ").append(funcDesc);
        if (isException) {
            sb.append(" **【异常响应帧】**");
        }
        sb.append("\n");

        if (isException && payloadLen >= 3) {
            int excCode = bytes[2] & 0xFF;
            sb.append("- **异常码 (Exception Code)**: `0x").append(String.format("%02X", excCode))
                    .append("` — ").append(EXCEPTION_CODES.getOrDefault(excCode, "厂商自定义异常码")).append("\n");
        } else if ((baseFunc == 0x01 || baseFunc == 0x02 || baseFunc == 0x03 || baseFunc == 0x04) && payloadLen == 6) {
            int startAddr = ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);
            int quantity = ((bytes[4] & 0xFF) << 8) | (bytes[5] & 0xFF);
            sb.append("- **主站请求语义**: 起始寄存器地址 `0x").append(String.format("%04X", startAddr))
                    .append("` (").append(startAddr).append(")，读取数量 `").append(quantity).append("`\n");
        } else if ((baseFunc == 0x03 || baseFunc == 0x04) && payloadLen >= 5 && (bytes[2] & 0xFF) == payloadLen - 3) {
            int byteCount = bytes[2] & 0xFF;
            List<String> regValues = new ArrayList<>();
            for (int i = 3; i + 1 < payloadLen; i += 2) {
                int val = ((bytes[i] & 0xFF) << 8) | (bytes[i + 1] & 0xFF);
                regValues.add(String.format("0x%04X (%d)", val, val));
            }
            sb.append("- **从站响应数据区**: 字节数 ").append(byteCount)
                    .append("，16 位大端寄存器值: ").append(String.join(", ", regValues)).append("\n");
        } else if (baseFunc == 0x06 && payloadLen == 6) {
            int regAddr = ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);
            int regVal = ((bytes[4] & 0xFF) << 8) | (bytes[5] & 0xFF);
            sb.append("- **写单寄存器语义**: 地址 `0x").append(String.format("%04X", regAddr))
                    .append("`，写入值 `0x").append(String.format("%04X", regVal)).append("` (").append(regVal).append(")\n");
        }

        sb.append("- **CRC-16/MODBUS (多项式 0xA001, 初值 0xFFFF) 校验**: ");
        if (crcValid) {
            sb.append("通过 (`").append(String.format("%02X %02X", actualLo, actualHi)).append("` 低字节在前)");
        } else {
            sb.append("失败！报文末尾为 `").append(String.format("%02X %02X", actualLo, actualHi))
                    .append("`，正确应为 `").append(String.format("%02X %02X", expectedLo, expectedHi))
                    .append("` (16位校验值 `0x").append(String.format("%04X", expectedCrc)).append("`)。\n")
                    .append("- **RS-485 排障建议**: 检查总线两端 120Ω 终端电阻、A/B 差分线序反接、波特率/校验位一致性及收发切换 (DE/RE) 延时。");
        }
        return sb.toString();
    }

    @Tool(description = "Validate MQTT topic wildcard matching (+ and # and $SYS rules) and diagnose KeepAlive timeout, QoS delivery semantics, CleanSession persistence, and exponential backoff reconnection risks.")
    public String diagnoseMqttSessionAndTopic(
            @ToolParam(description = "MQTT subscription topic filter, e.g. 'iot/+/sensor/#'") String topicFilter,
            @ToolParam(description = "MQTT publish topic, e.g. 'iot/gw01/sensor/temp'") String publishTopic,
            @ToolParam(description = "KeepAlive interval in seconds (optional)", required = false) Integer keepAliveSec,
            @ToolParam(description = "QoS level 0, 1, or 2 (optional)", required = false) Integer qos,
            @ToolParam(description = "cleanSession flag true/false (optional)", required = false) Boolean cleanSession) {
        if (topicFilter == null || topicFilter.isBlank() || publishTopic == null || publishTopic.isBlank()) {
            return "订阅过滤器与发布主题均不能为空。";
        }

        List<String> filterErrors = validateTopicFilter(topicFilter);
        List<String> publishErrors = validatePublishTopic(publishTopic);
        boolean matched = filterErrors.isEmpty() && publishErrors.isEmpty()
                && doesMqttTopicMatch(topicFilter, publishTopic);

        StringBuilder sb = new StringBuilder();
        sb.append("### MQTT 会话与主题诊断报告\n");
        sb.append("- **订阅过滤器**: `").append(topicFilter).append("`\n");
        sb.append("- **发布主题**: `").append(publishTopic).append("`\n");
        if (!filterErrors.isEmpty() || !publishErrors.isEmpty()) {
            sb.append("- **规范校验结果**: 非法主题\n");
            for (String err : filterErrors) {
                sb.append("  - 订阅过滤器错误: ").append(err).append("\n");
            }
            for (String err : publishErrors) {
                sb.append("  - 发布主题错误: ").append(err).append("\n");
            }
        } else {
            sb.append("- **主题匹配结果**: ").append(matched ? "匹配 (MATCH)" : "不匹配 (NO MATCH)").append("\n");
            if (!matched && topicFilter.contains("//")) {
                sb.append("  - 提示: 主题中的 `//` 会被解析为包含空字符的独立层级。\n");
            }
        }

        if (keepAliveSec != null) {
            if (keepAliveSec <= 0) {
                sb.append("- **KeepAlive 诊断**: 设为 `0` 将禁用协议级心跳保活，NAT 网关或半开 TCP 连接失效后 Broker 无法及时触发遗嘱消息 (LWT)。\n");
            } else {
                double brokerTimeout = keepAliveSec * 1.5;
                sb.append("- **KeepAlive 诊断**: `KeepAlive=").append(keepAliveSec)
                        .append("s`，Broker 依据 1.5 倍规则在 `").append(String.format(Locale.ROOT, "%.1f", brokerTimeout))
                        .append("s` 无报文后判定掉线并发布遗嘱消息 (LWT)。");
                if (keepAliveSec > 180) {
                    sb.append(" 注意：蜂窝 NB-IoT/4G NAT 映射通常在 60~180s 老化，建议压低至 60~120s。\n");
                } else if (keepAliveSec < 15) {
                    sb.append(" 注意：过短心跳会显著抬高电池终端射频唤醒功耗与弱网误判掉线率。\n");
                } else {
                    sb.append(" 该区间兼顾弱网容错与及时离线感知。\n");
                }
            }
        }

        if (qos != null || cleanSession != null) {
            int q = qos != null ? qos : 0;
            boolean clean = cleanSession == null || cleanSession;
            sb.append("- **QoS 与会话持久性诊断**: 当前 `QoS=").append(q)
                    .append("`, `cleanSession=").append(clean).append("`。");
            if (q >= 1 && clean) {
                sb.append(" **存在风险**：`cleanSession=true` 时 Broker 在设备掉线期间会丢弃离线订阅队列，无法发挥 `QoS ")
                        .append(q).append("`（如 PUBACK 确认后）离线补偿投递能力；请改用固定 `ClientId` + `cleanSession=false`。\n");
            } else if (q == 1) {
                sb.append(" `QoS 1` 依赖 `PUBACK` 保证“至少一次”投递，弱网重传时可能出现重复消息，消费端务必基于消息序号幂等去重。\n");
            } else if (q == 2) {
                sb.append(" `QoS 2` 通过四步握手（PUBLISH/PUBREC/PUBREL/PUBCOMP）保证精确一次，但高并发边缘网关下吞吐与内存开销翻倍。\n");
            } else {
                sb.append(" `QoS 0` 无确认重传机制，仅适用于高频非关键遥测。\n");
            }
        }

        sb.append("- **重连建议**: 客户端应采用带 ±20% 随机抖动 (Jitter) 的指数退避（例如基数 `2s -> 4s -> 8s ...` 封顶 `60s`），避免基站恢复瞬间产生重连风暴。");
        return sb.toString();
    }

    public static int computeModbusCrc16(byte[] data, int length) {
        int crc = 0xFFFF;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 0xFF);
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 0x0001) != 0) {
                    crc = (crc >>> 1) ^ 0xA001;
                } else {
                    crc >>>= 1;
                }
            }
        }
        return crc & 0xFFFF;
    }

    public static boolean doesMqttTopicMatch(String topicFilter, String publishTopic) {
        if (topicFilter == null || publishTopic == null) {
            return false;
        }
        String[] filterLevels = topicFilter.split("/", -1);
        String[] topicLevels = publishTopic.split("/", -1);

        // MQTT 规定以 + 或 # 开头的过滤器不能匹配 $SYS 等以 $ 开头的系统主题
        if (publishTopic.startsWith("$") && (topicFilter.startsWith("+") || topicFilter.startsWith("#"))) {
            return false;
        }

        for (int i = 0; i < filterLevels.length; i++) {
            String fl = filterLevels[i];
            if ("#".equals(fl)) {
                return i == filterLevels.length - 1;
            }
            if (i >= topicLevels.length) {
                return false;
            }
            if (!"+".equals(fl) && !fl.equals(topicLevels[i])) {
                return false;
            }
        }
        return filterLevels.length == topicLevels.length;
    }

    private List<String> validateTopicFilter(String filter) {
        List<String> errors = new ArrayList<>();
        String[] levels = filter.split("/", -1);
        for (int i = 0; i < levels.length; i++) {
            String lv = levels[i];
            if (lv.contains("#")) {
                if (!"#".equals(lv) || i != levels.length - 1) {
                    errors.add("多层通配符 `#` 必须独占整个层级且只能位于主题末尾");
                }
            }
            if (lv.contains("+") && !"+".equals(lv)) {
                errors.add("单层通配符 `+` 必须独占整个主题层级，不能与字符混用: `" + lv + "`");
            }
        }
        return errors;
    }

    private List<String> validatePublishTopic(String topic) {
        List<String> errors = new ArrayList<>();
        if (topic.contains("+") || topic.contains("#")) {
            errors.add("发布主题不允许包含通配符 `+` 或 `#`");
        }
        return errors;
    }

    private byte[] parseHexBytes(String hexInput) {
        String cleaned = hexInput.replaceAll("(?i)0x", "")
                .replaceAll("[\\s,;:\\-_]+", "");
        if (cleaned.isEmpty() || cleaned.length() % 2 != 0 || !cleaned.matches("^[0-9a-fA-F]+$")) {
            throw new IllegalArgumentException("请输入偶数长度的合法十六进制字符（可含空格或 0x 前缀）");
        }
        byte[] result = new byte[cleaned.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(cleaned.substring(i * 2, i * 2 + 2), 16);
        }
        return result;
    }
}

package com.lumibee.hive.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 物联网工程协议与总线排障工具：
 * 1. Modbus-RTU 十六进制报文解析与 CRC-16/MODBUS（0xA001）校验
 * 2. MQTT 主题通配符（+/ # / $SYS）匹配验证与 KeepAlive / QoS / CleanSession 诊断
 * 3. CoAP (RFC 7252) 二进制报文头、Token、Option 与 Payload 解析
 */
public class IotProtocolDiagnosticTool {

    private static final int MAX_HEX_CHARS = 2048;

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

    private static final Map<Integer, String> COAP_TYPES = Map.of(
            0, "CON (需确认)",
            1, "NON (无需确认)",
            2, "ACK (确认)",
            3, "RST (复位)"
    );

    public record ProtocolDiagnosticResult(
            String protocol,
            boolean valid,
            String severity,
            String summary,
            String markdownReport,
            Map<String, Object> fields,
            String suggestedRagQuery) {
    }

    @Tool(description = "Decode and verify a Modbus-RTU hexadecimal frame (including Slave ID, Function Code, Register/Payload fields, and CRC-16/MODBUS 0xA001 checksum verification). Use this whenever debugging RS-485/Modbus-RTU frames or CRC16 errors.")
    public String diagnoseModbusRtuFrame(
            @ToolParam(description = "Modbus-RTU frame in hex string, e.g. '01 03 00 00 00 02 C4 0B'") String hexFrame) {
        return analyzeModbusRtuFrame(hexFrame).markdownReport();
    }

    public ProtocolDiagnosticResult analyzeModbusRtuFrame(String hexFrame) {
        if (hexFrame == null || hexFrame.isBlank()) {
            return new ProtocolDiagnosticResult("MODBUS_RTU", false, "WARN", "报文为空",
                    "Modbus-RTU 报文不能为空，请提供十六进制字节串。", Map.of(), "Modbus-RTU 帧格式 CRC-16 校验");
        }
        if (hexFrame.length() > MAX_HEX_CHARS) {
            return new ProtocolDiagnosticResult("MODBUS_RTU", false, "WARN", "报文超出长度上限",
                    "十六进制报文长度超过 " + MAX_HEX_CHARS + " 字符上限。", Map.of(), "Modbus-RTU 最大帧长 256 字节");
        }
        byte[] bytes;
        try {
            bytes = parseHexBytes(hexFrame);
        } catch (IllegalArgumentException e) {
            return new ProtocolDiagnosticResult("MODBUS_RTU", false, "WARN", "十六进制格式错误",
                    "十六进制报文解析失败：" + e.getMessage(), Map.of(), "Modbus-RTU 十六进制报文解析");
        }
        if (bytes.length < 4) {
            return new ProtocolDiagnosticResult("MODBUS_RTU", false, "WARN", "帧长度不足",
                    "Modbus-RTU 帧长度不足（至少需 4 字节：地址 + 功能码 + 2 字节 CRC16），当前仅 " + bytes.length + " 字节。",
                    Map.of("length", bytes.length), "Modbus-RTU 帧长度与 CRC16 校验");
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

        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("length", bytes.length);
        fields.put("slaveId", slaveId);
        fields.put("functionCode", String.format("0x%02X", funcCode));
        fields.put("isException", isException);
        fields.put("crcValid", crcValid);
        fields.put("actualCrc", String.format("%02X %02X", actualLo, actualHi));
        fields.put("expectedCrc", String.format("%02X %02X", expectedLo, expectedHi));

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

        String suggestedQuery;
        String severity;
        String summary;

        if (isException && payloadLen >= 3) {
            int excCode = bytes[2] & 0xFF;
            fields.put("exceptionCode", String.format("0x%02X", excCode));
            sb.append("- **异常码 (Exception Code)**: `0x").append(String.format("%02X", excCode))
                    .append("` — ").append(EXCEPTION_CODES.getOrDefault(excCode, "厂商自定义异常码")).append("\n");
            suggestedQuery = String.format("Modbus-RTU 异常码 0x%02X 寄存器地址越界 排查", excCode);
            severity = "WARN";
            summary = "Modbus 异常响应 0x" + String.format("%02X", excCode);
        } else if ((baseFunc == 0x01 || baseFunc == 0x02 || baseFunc == 0x03 || baseFunc == 0x04) && payloadLen == 6) {
            int startAddr = ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);
            int quantity = ((bytes[4] & 0xFF) << 8) | (bytes[5] & 0xFF);
            fields.put("startAddress", String.format("0x%04X", startAddr));
            fields.put("quantity", quantity);
            sb.append("- **主站请求语义**: 起始寄存器地址 `0x").append(String.format("%04X", startAddr))
                    .append("` (").append(startAddr).append(")，读取数量 `").append(quantity).append("`\n");
            suggestedQuery = "Modbus-RTU 0x03 保持寄存器 读取与 RS-485 DE/RE 切换";
            severity = crcValid ? "INFO" : "CRITICAL";
            summary = crcValid ? "Modbus 请求帧校验通过" : "Modbus 请求帧 CRC-16 校验失败";
        } else if ((baseFunc == 0x03 || baseFunc == 0x04) && payloadLen >= 5 && (bytes[2] & 0xFF) == payloadLen - 3) {
            int byteCount = bytes[2] & 0xFF;
            List<String> regValues = new ArrayList<>();
            for (int i = 3; i + 1 < payloadLen; i += 2) {
                int val = ((bytes[i] & 0xFF) << 8) | (bytes[i + 1] & 0xFF);
                regValues.add(String.format("0x%04X (%d)", val, val));
            }
            fields.put("registers", regValues);
            sb.append("- **从站响应数据区**: 字节数 ").append(byteCount)
                    .append("，16 位大端寄存器值: ").append(String.join(", ", regValues)).append("\n");
            suggestedQuery = "Modbus-RTU 响应数据解析 与 RS-485 干扰排查";
            severity = crcValid ? "INFO" : "CRITICAL";
            summary = crcValid ? "Modbus 响应帧校验通过" : "Modbus 响应帧 CRC-16 校验失败";
        } else if (baseFunc == 0x06 && payloadLen == 6) {
            int regAddr = ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);
            int regVal = ((bytes[4] & 0xFF) << 8) | (bytes[5] & 0xFF);
            fields.put("registerAddress", String.format("0x%04X", regAddr));
            fields.put("registerValue", regVal);
            sb.append("- **写单寄存器语义**: 地址 `0x").append(String.format("%04X", regAddr))
                    .append("`，写入值 `0x").append(String.format("%04X", regVal)).append("` (").append(regVal).append(")\n");
            suggestedQuery = "Modbus-RTU 0x06 写保持寄存器";
            severity = crcValid ? "INFO" : "CRITICAL";
            summary = crcValid ? "Modbus 写单寄存器校验通过" : "Modbus 写单寄存器 CRC-16 失败";
        } else {
            suggestedQuery = "Modbus-RTU 帧格式 RS-485 CRC-16 错误";
            severity = crcValid ? "INFO" : "CRITICAL";
            summary = crcValid ? "Modbus 帧校验通过" : "Modbus 帧 CRC-16 校验失败";
        }

        sb.append("- **CRC-16/MODBUS (多项式 0xA001, 初值 0xFFFF) 校验**: ");
        if (crcValid) {
            sb.append("通过 (`").append(String.format("%02X %02X", actualLo, actualHi)).append("` 低字节在前)");
        } else {
            sb.append("失败！报文末尾为 `").append(String.format("%02X %02X", actualLo, actualHi))
                    .append("`，正确应为 `").append(String.format("%02X %02X", expectedLo, expectedHi))
                    .append("` (16位校验值 `0x").append(String.format("%04X", expectedCrc)).append("`)。\n")
                    .append("- **RS-485 排障建议**: 检查总线两端 120Ω 终端电阻、A/B 差分线序反接、波特率/校验位一致性及收发切换 (DE/RE) 延时。");
            suggestedQuery = "RS-485 CRC-16 校验失败 120Ω 终端电阻 MAX485 DE/RE 延时";
            severity = "CRITICAL";
        }
        return new ProtocolDiagnosticResult("MODBUS_RTU", crcValid && !isException, severity, summary,
                sb.toString(), fields, suggestedQuery);
    }

    @Tool(description = "Validate MQTT topic wildcard matching (+ and # and $SYS rules) and diagnose KeepAlive timeout, QoS delivery semantics, CleanSession persistence, and exponential backoff reconnection risks.")
    public String diagnoseMqttSessionAndTopic(
            @ToolParam(description = "MQTT subscription topic filter, e.g. 'iot/+/sensor/#'") String topicFilter,
            @ToolParam(description = "MQTT publish topic, e.g. 'iot/gw01/sensor/temp'") String publishTopic,
            @ToolParam(description = "KeepAlive interval in seconds (optional)", required = false) Integer keepAliveSec,
            @ToolParam(description = "QoS level 0, 1, or 2 (optional)", required = false) Integer qos,
            @ToolParam(description = "cleanSession flag true/false (optional)", required = false) Boolean cleanSession) {
        return analyzeMqttSessionAndTopic(topicFilter, publishTopic, keepAliveSec, qos, cleanSession).markdownReport();
    }

    public ProtocolDiagnosticResult analyzeMqttSessionAndTopic(
            String topicFilter,
            String publishTopic,
            Integer keepAliveSec,
            Integer qos,
            Boolean cleanSession) {
        if (topicFilter == null || topicFilter.isBlank() || publishTopic == null || publishTopic.isBlank()) {
            return new ProtocolDiagnosticResult("MQTT", false, "WARN", "主题参数缺失",
                    "订阅过滤器与发布主题均不能为空。", Map.of(), "MQTT 主题通配符匹配规则");
        }

        List<String> filterErrors = validateTopicFilter(topicFilter);
        List<String> publishErrors = validatePublishTopic(publishTopic);
        boolean valid = filterErrors.isEmpty() && publishErrors.isEmpty();
        boolean matched = valid && doesMqttTopicMatch(topicFilter, publishTopic);

        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("topicFilter", topicFilter);
        fields.put("publishTopic", publishTopic);
        fields.put("valid", valid);
        fields.put("matched", matched);
        if (keepAliveSec != null) fields.put("keepAliveSec", keepAliveSec);
        if (qos != null) fields.put("qos", qos);
        if (cleanSession != null) fields.put("cleanSession", cleanSession);

        StringBuilder sb = new StringBuilder();
        sb.append("### MQTT 会话与主题诊断报告\n");
        sb.append("- **订阅过滤器**: `").append(topicFilter).append("`\n");
        sb.append("- **发布主题**: `").append(publishTopic).append("`\n");
        if (!valid) {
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

        String severity = valid ? "INFO" : "WARN";
        if (keepAliveSec != null) {
            if (keepAliveSec <= 0) {
                severity = "WARN";
                sb.append("- **KeepAlive 诊断**: 设为 `0` 将禁用协议级心跳保活，NAT 网关或半开 TCP 连接失效后 Broker 无法及时触发遗嘱消息 (LWT)。\n");
            } else {
                double brokerTimeout = keepAliveSec * 1.5;
                sb.append("- **KeepAlive 诊断**: `KeepAlive=").append(keepAliveSec)
                        .append("s`，Broker 依据 1.5 倍规则在 `").append(String.format(Locale.ROOT, "%.1f", brokerTimeout))
                        .append("s` 无报文后判定掉线并发布遗嘱消息 (LWT)。");
                if (keepAliveSec > 180) {
                    severity = "WARN";
                    sb.append(" 注意：蜂窝 NB-IoT/4G NAT 映射通常在 60~180s 老化，建议压低至 60~120s。\n");
                } else if (keepAliveSec < 15) {
                    severity = "WARN";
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
                severity = "WARN";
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
        String suggestedQuery = (qos != null && qos >= 1 && Boolean.TRUE.equals(cleanSession))
                ? "MQTT QoS1 CleanSession 会话接管 遗嘱消息 LWT"
                : "MQTT KeepAlive 1.5倍超时 指数退避 重连风暴";
        String summary = !valid ? "MQTT 主题规范校验失败" : (matched ? "MQTT 主题匹配成功" : "MQTT 主题不匹配");
        return new ProtocolDiagnosticResult("MQTT", valid, severity, summary, sb.toString(), fields, suggestedQuery);
    }

    @Tool(description = "Decode a CoAP (RFC 7252) packet in hexadecimal format, parsing version, type (CON/NON/ACK/RST), token length, method/response code, message ID, and payload preview.")
    public String diagnoseCoapPacket(
            @ToolParam(description = "CoAP packet in hex string, e.g. '40 01 12 34'") String hexPacket) {
        return analyzeCoapPacket(hexPacket).markdownReport();
    }

    public ProtocolDiagnosticResult analyzeCoapPacket(String hexPacket) {
        if (hexPacket == null || hexPacket.isBlank()) {
            return new ProtocolDiagnosticResult("COAP", false, "WARN", "报文为空",
                    "CoAP 报文不能为空，请提供至少 4 字节十六进制串。", Map.of(), "CoAP RFC 7252 帧格式");
        }
        if (hexPacket.length() > MAX_HEX_CHARS) {
            return new ProtocolDiagnosticResult("COAP", false, "WARN", "报文超长",
                    "CoAP 报文长度超过 " + MAX_HEX_CHARS + " 字符上限。", Map.of(), "CoAP 块传输 Block-wise");
        }
        byte[] bytes;
        try {
            bytes = parseHexBytes(hexPacket);
        } catch (IllegalArgumentException e) {
            return new ProtocolDiagnosticResult("COAP", false, "WARN", "十六进制格式错误",
                    "CoAP 报文解析失败：" + e.getMessage(), Map.of(), "CoAP 报文十六进制编码");
        }
        if (bytes.length < 4) {
            return new ProtocolDiagnosticResult("COAP", false, "WARN", "CoAP 固定头不完整",
                    "CoAP 固定头部至少 4 字节，当前仅 " + bytes.length + " 字节。",
                    Map.of("length", bytes.length), "CoAP 4字节固定头部");
        }

        int b0 = bytes[0] & 0xFF;
        int version = (b0 >>> 6) & 0x03;
        int type = (b0 >>> 4) & 0x03;
        int tkl = b0 & 0x0F;
        int code = bytes[1] & 0xFF;
        int codeClass = (code >>> 5) & 0x07;
        int codeDetail = code & 0x1F;
        String codeStr = String.format("%d.%02d", codeClass, codeDetail);
        int msgId = ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);

        boolean valid = version == 1 && tkl <= 8 && bytes.length >= 4 + tkl;
        String typeName = COAP_TYPES.getOrDefault(type, "UNKNOWN");

        String tokenHex = "";
        if (tkl > 0 && tkl <= 8 && bytes.length >= 4 + tkl) {
            StringBuilder th = new StringBuilder();
            for (int i = 0; i < tkl; i++) {
                th.append(String.format("%02X", bytes[4 + i] & 0xFF));
            }
            tokenHex = th.toString();
        }

        String payloadPreview = "";
        int payloadStart = -1;
        for (int i = 4 + Math.min(tkl, 8); i < bytes.length; i++) {
            if ((bytes[i] & 0xFF) == 0xFF) {
                payloadStart = i + 1;
                break;
            }
        }
        if (payloadStart > 0 && payloadStart < bytes.length) {
            payloadPreview = new String(bytes, payloadStart, bytes.length - payloadStart, StandardCharsets.UTF_8)
                    .replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", ".");
            if (payloadPreview.length() > 160) {
                payloadPreview = payloadPreview.substring(0, 160) + "...";
            }
        }

        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("version", version);
        fields.put("type", typeName);
        fields.put("tokenLength", tkl);
        fields.put("code", codeStr);
        fields.put("messageId", String.format("0x%04X", msgId));
        if (!tokenHex.isEmpty()) fields.put("token", tokenHex);
        if (!payloadPreview.isEmpty()) fields.put("payload", payloadPreview);

        StringBuilder sb = new StringBuilder();
        sb.append("### CoAP (RFC 7252) 报文诊断报告\n");
        sb.append("- **协议版本 (Ver)**: `").append(version).append("`").append(version == 1 ? " (合法)\n" : " **【非法，应为 1】**\n");
        sb.append("- **报文类型 (T)**: `").append(typeName).append("`\n");
        sb.append("- **Token 长度 (TKL)**: `").append(tkl).append("`");
        if (tkl > 8) {
            sb.append(" **【非法，RFC 7252 限制 TKL <= 8】**");
        }
        sb.append("\n");
        sb.append("- **请求/响应码 (Code)**: `").append(codeStr).append("`\n");
        sb.append("- **消息 ID (Message ID)**: `0x").append(String.format("%04X", msgId)).append("` (").append(msgId).append(")\n");
        if (!tokenHex.isEmpty()) {
            sb.append("- **Token**: `").append(tokenHex).append("`\n");
        }
        if (!payloadPreview.isEmpty()) {
            sb.append("- **载荷预览**: `").append(payloadPreview).append("`\n");
        }
        if (type == 0) {
            sb.append("- **可靠性建议**: `CON` 消息在 UDP 弱网下默认 `ACK_TIMEOUT=2s`，指数退避最多重传 4 次；高丢包率时建议排查 MTU 分片与 Observe 心跳。");
        } else if (type == 3) {
            sb.append("- **异常提示**: 收到 `RST` 复位帧，通常表示接收端无法识别该 Message ID 或端口上下文已过期。");
        }

        String severity = !valid ? "CRITICAL" : (type == 3 || codeClass >= 4 ? "WARN" : "INFO");
        String summary = !valid ? "CoAP 报文头校验失败" : String.format("CoAP %s (%s) MID=0x%04X", typeName, codeStr, msgId);
        String suggestedQuery = (type == 0 || severity.equals("WARN"))
                ? "CoAP CON 重传退避 ACK_TIMEOUT UDP 丢包 DTLS"
                : "CoAP RFC 7252 报文结构 Observe 订阅";
        return new ProtocolDiagnosticResult("COAP", valid, severity, summary, sb.toString(), fields, suggestedQuery);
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

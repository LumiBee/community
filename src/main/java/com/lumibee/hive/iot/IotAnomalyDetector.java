package com.lumibee.hive.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.tools.IotProtocolDiagnosticTool;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 物联网边缘遥测异常检测器，覆盖 4 类典型教学与工业排障故障模式。
 */
@Component
public class IotAnomalyDetector {

    public static final String FAULT_RS485_CRC = "RS485_CRC";
    public static final String FAULT_RECONNECT_STORM = "ESP32_RECONNECT_STORM";
    public static final String FAULT_COAP_PACKET_LOSS = "COAP_PACKET_LOSS";
    public static final String FAULT_SENSOR_ANOMALY = "SENSOR_ANOMALY";

    private final IotProtocolDiagnosticTool diagnosticTool = new IotProtocolDiagnosticTool();
    private final ObjectMapper objectMapper;

    public IotAnomalyDetector(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Optional<IotFaultEvent> detect(IotTelemetryLog telemetry) {
        if (telemetry == null || telemetry.getDeviceId() == null) {
            return Optional.empty();
        }
        if (telemetry.getCrcErrorRate() != null && telemetry.getCrcErrorRate() >= 0.08) {
            IotProtocolDiagnosticTool.ProtocolDiagnosticResult diag = telemetry.getRawFrameHex() != null
                    ? diagnosticTool.analyzeModbusRtuFrame(telemetry.getRawFrameHex())
                    : null;
            return Optional.of(buildEvent(
                    telemetry.getDeviceId(),
                    FAULT_RS485_CRC,
                    telemetry.getCrcErrorRate() >= 0.2 ? "CRITICAL" : "WARN",
                    String.format("RS-485 总线 CRC-16 错误率异常升高至 %.1f%%", telemetry.getCrcErrorRate() * 100),
                    telemetry.getRawFrameHex(),
                    diag,
                    diag != null ? diag.suggestedRagQuery() : "RS-485 CRC-16 校验失败 120Ω 终端电阻 MAX485 DE/RE"));
        }
        if ((telemetry.getReconnectCount() != null && telemetry.getReconnectCount() >= 5)
                || (telemetry.getFreeHeapKb() != null && telemetry.getFreeHeapKb() < 40)) {
            return Optional.of(buildEvent(
                    telemetry.getDeviceId(),
                    FAULT_RECONNECT_STORM,
                    (telemetry.getFreeHeapKb() != null && telemetry.getFreeHeapKb() < 24) ? "CRITICAL" : "WARN",
                    String.format("ESP32 异常重连风暴/堆内存告警（重连 %d 次，可用堆 %s KB）",
                            telemetry.getReconnectCount() != null ? telemetry.getReconnectCount() : 0,
                            telemetry.getFreeHeapKb() != null ? telemetry.getFreeHeapKb() : "N/A"),
                    telemetry.getRawFrameHex(),
                    null,
                    "ESP32 MQTT 重连风暴 指数退避 堆内存泄漏 KeepAlive"));
        }
        if (telemetry.getPacketLossPct() != null && telemetry.getPacketLossPct() >= 15.0) {
            IotProtocolDiagnosticTool.ProtocolDiagnosticResult diag = telemetry.getRawFrameHex() != null
                    ? diagnosticTool.analyzeCoapPacket(telemetry.getRawFrameHex())
                    : null;
            return Optional.of(buildEvent(
                    telemetry.getDeviceId(),
                    FAULT_COAP_PACKET_LOSS,
                    telemetry.getPacketLossPct() >= 30.0 ? "CRITICAL" : "WARN",
                    String.format("CoAP/UDP 链路丢包率达到 %.1f%%", telemetry.getPacketLossPct()),
                    telemetry.getRawFrameHex(),
                    diag,
                    diag != null ? diag.suggestedRagQuery() : "CoAP CON 重传退避 ACK_TIMEOUT UDP 丢包 DTLS"));
        }
        if (telemetry.getTemperatureC() != null && (telemetry.getTemperatureC() > 80.0 || telemetry.getTemperatureC() < -35.0)) {
            return Optional.of(buildEvent(
                    telemetry.getDeviceId(),
                    FAULT_SENSOR_ANOMALY,
                    "WARN",
                    String.format("SHT3x 温湿度采样越界（当前温度 %.1f℃）", telemetry.getTemperatureC()),
                    telemetry.getRawFrameHex(),
                    null,
                    "SHT3x I2C CRC 校验 传感器异常漂移 供电去耦"));
        }
        return Optional.empty();
    }

    private IotFaultEvent buildEvent(
            String deviceId,
            String faultType,
            String severity,
            String summary,
            String rawFrameHex,
            IotProtocolDiagnosticTool.ProtocolDiagnosticResult diag,
            String suggestedQuery) {
        IotFaultEvent event = new IotFaultEvent();
        event.setDeviceId(deviceId);
        event.setFaultType(faultType);
        event.setSeverity(severity);
        event.setSummary(summary);
        event.setRawFrameHex(rawFrameHex);
        event.setSuggestedRagQuery(suggestedQuery);
        event.setStatus("OPEN");
        event.setCreatedAt(LocalDateTime.now());
        if (diag != null) {
            try {
                event.setDiagnosticJson(objectMapper.writeValueAsString(diag));
            } catch (Exception ignored) {
                // optional JSON snapshot
            }
        }
        return event;
    }
}

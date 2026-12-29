package com.lumibee.hive.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IotProtocolDiagnosticToolTest {

    private final IotProtocolDiagnosticTool tool = new IotProtocolDiagnosticTool();

    @Test
    void decodesValidModbusRtuRequestAndComputesExactCrc16() {
        String report = tool.diagnoseModbusRtuFrame("01 03 00 00 00 02 C4 0B");
        assertTrue(report.contains("0x01"));
        assertTrue(report.contains("0x03"));
        assertTrue(report.contains("读保持寄存器"));
        assertTrue(report.contains("通过"));
        assertTrue(report.contains("C4 0B"));
    }

    @Test
    void detectsWrongCrc16AndSuggestsExpectedChecksum() {
        String report = tool.diagnoseModbusRtuFrame("01 03 00 00 00 02 FF FF");
        assertTrue(report.contains("失败"));
        assertTrue(report.contains("C4 0B"));
        assertTrue(report.contains("RS-485"));
    }

    @Test
    void decodesModbusExceptionResponseFrame() {
        int crc = IotProtocolDiagnosticTool.computeModbusCrc16(new byte[]{0x01, (byte) 0x83, 0x02}, 3);
        String hex = String.format("01 83 02 %02X %02X", crc & 0xFF, (crc >>> 8) & 0xFF);
        String report = tool.diagnoseModbusRtuFrame(hex);
        assertTrue(report.contains("异常响应帧"));
        assertTrue(report.contains("非法数据地址"));
        assertTrue(report.contains("通过"));
    }

    @Test
    void validatesMqttTopicWildcardsAndSessionPersistenceRisks() {
        assertTrue(IotProtocolDiagnosticTool.doesMqttTopicMatch("iot/+/sensor/#", "iot/gw01/sensor/temp/ch1"));
        assertFalse(IotProtocolDiagnosticTool.doesMqttTopicMatch("+/monitor/clients", "$SYS/monitor/clients"));
        assertTrue(IotProtocolDiagnosticTool.doesMqttTopicMatch("$SYS/#", "$SYS/broker/clients/connected"));

        String report = tool.diagnoseMqttSessionAndTopic(
                "iot/+/telemetry/#",
                "iot/edge01/telemetry/voltage",
                240,
                1,
                true);
        assertTrue(report.contains("匹配 (MATCH)"));
        assertTrue(report.contains("360.0s"));
        assertTrue(report.contains("cleanSession=true"));
        assertTrue(report.contains("PUBACK"));
    }
}

package com.lumibee.hive.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.tools.IotProtocolDiagnosticTool;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IotWorkspaceTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(bean);
        return p;
    }

    @Test
    void decodesCoapPacketAndRejectsOversizedHexInput() {
        IotProtocolDiagnosticTool tool = new IotProtocolDiagnosticTool();
        IotProtocolDiagnosticTool.ProtocolDiagnosticResult ok =
                tool.analyzeCoapPacket("40 01 1A 2B FF 7B 22 74 22 3A 32 36 7D");
        assertTrue(ok.valid());
        assertEquals("COAP", ok.protocol());
        assertEquals("0.01", ok.fields().get("code"));
        assertEquals("{\"t\":26}", ok.fields().get("payload"));
        assertNotNull(ok.suggestedRagQuery());

        String oversized = "AA".repeat(1200);
        IotProtocolDiagnosticTool.ProtocolDiagnosticResult tooLong = tool.analyzeModbusRtuFrame(oversized);
        assertFalse(tooLong.valid());
    }

    @Test
    void detectsAllFourFaultModesAndExportsPdfReport() {
        ObjectMapper mapper = new ObjectMapper();
        IotAnomalyDetector detector = new IotAnomalyDetector(mapper);

        IotTelemetryLog crc = new IotTelemetryLog();
        crc.setDeviceId("gw-stm32-rs485-01");
        crc.setCrcErrorRate(0.25);
        crc.setRawFrameHex("01 03 04 00 FA 02 10 FF EE");
        Optional<IotFaultEvent> f1 = detector.detect(crc);
        assertTrue(f1.isPresent());
        assertEquals(IotAnomalyDetector.FAULT_RS485_CRC, f1.get().getFaultType());
        assertEquals("CRITICAL", f1.get().getSeverity());

        IotTelemetryLog storm = new IotTelemetryLog();
        storm.setDeviceId("node-esp32-env-02");
        storm.setReconnectCount(9);
        storm.setFreeHeapKb(18);
        assertEquals(IotAnomalyDetector.FAULT_RECONNECT_STORM, detector.detect(storm).orElseThrow().getFaultType());

        IotTelemetryLog coap = new IotTelemetryLog();
        coap.setDeviceId("gw-coap-bridge-03");
        coap.setPacketLossPct(35.0);
        coap.setRawFrameHex("40 01 1A 2B");
        assertEquals(IotAnomalyDetector.FAULT_COAP_PACKET_LOSS, detector.detect(coap).orElseThrow().getFaultType());

        IotTelemetryLog sensor = new IotTelemetryLog();
        sensor.setDeviceId("node-esp32-env-02");
        sensor.setTemperatureC(96.0);
        assertEquals(IotAnomalyDetector.FAULT_SENSOR_ANOMALY, detector.detect(sensor).orElseThrow().getFaultType());

        MqttTelemetryGatewayService gateway = new MqttTelemetryGatewayService(
                providerOf(null), providerOf(null), providerOf(null), providerOf(null),
                detector, mapper, true);
        gateway.init();
        assertEquals(3, gateway.listDevices().size());

        Map<String, Object> injected = gateway.injectFault("gw-stm32-rs485-01", IotAnomalyDetector.FAULT_RS485_CRC);
        IotFaultEvent fault = (IotFaultEvent) injected.get("fault");
        assertNotNull(fault);

        IotFaultDiagnosisService diagService = new IotFaultDiagnosisService(
                gateway, providerOf(null), providerOf(null), providerOf(null), mapper);
        byte[] pdf = diagService.exportFaultReportPdf(fault.getId());
        assertTrue(pdf.length > 200);
        assertEquals("%PDF-", new String(pdf, 0, 5));
    }

    @Test
    void builtInIotCorpusContainsEighteenMarkdownDocuments() throws Exception {
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources("classpath*:rag/iot-corpus/*.md");
        assertEquals(18, resources.length);
    }
}

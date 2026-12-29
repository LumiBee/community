package com.lumibee.hive.iot;

import com.lumibee.hive.model.User;
import com.lumibee.hive.service.UserService;
import com.lumibee.hive.tools.IotProtocolDiagnosticTool;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.security.Principal;
import java.util.Map;

@RestController
@RequestMapping("/iot")
public class IotWorkspaceController {

    private final MqttTelemetryGatewayService gatewayService;
    private final IotFaultDiagnosisService diagnosisService;
    private final UserService userService;
    private final IotProtocolDiagnosticTool diagnosticTool = new IotProtocolDiagnosticTool();

    public IotWorkspaceController(
            MqttTelemetryGatewayService gatewayService,
            IotFaultDiagnosisService diagnosisService,
            UserService userService) {
        this.gatewayService = gatewayService;
        this.diagnosisService = diagnosisService;
        this.userService = userService;
    }

    @GetMapping("/devices")
    public ResponseEntity<?> listDevices() {
        return ResponseEntity.ok(gatewayService.listDevices());
    }

    @GetMapping("/telemetry")
    public ResponseEntity<?> listTelemetry(
            @RequestParam(value = "deviceId", required = false) String deviceId,
            @RequestParam(value = "limit", defaultValue = "60") int limit) {
        return ResponseEntity.ok(gatewayService.listTelemetry(deviceId, limit));
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamTelemetry(HttpServletResponse response) {
        if (response != null) {
            response.setHeader("X-Accel-Buffering", "no");
            response.setHeader("Cache-Control", "no-cache");
        }
        return gatewayService.subscribeStream();
    }

    @PostMapping("/inject-fault")
    public ResponseEntity<?> injectFault(
            @RequestBody Map<String, Object> body,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        String deviceId = body != null && body.get("deviceId") != null ? String.valueOf(body.get("deviceId")) : null;
        String faultType = body != null && body.get("faultType") != null ? String.valueOf(body.get("faultType")) : null;
        return ResponseEntity.ok(gatewayService.injectFault(deviceId, faultType));
    }

    @GetMapping("/faults")
    public ResponseEntity<?> listFaults(@RequestParam(value = "limit", defaultValue = "30") int limit) {
        return ResponseEntity.ok(gatewayService.listFaults(limit));
    }

    @GetMapping(value = "/faults/{id}/diagnose/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter diagnoseFaultStream(
            @PathVariable Long id,
            @AuthenticationPrincipal Principal principal,
            HttpServletResponse response) {
        if (response != null) {
            response.setHeader("X-Accel-Buffering", "no");
            response.setHeader("Cache-Control", "no-cache");
        }
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        Long userId = currentUser != null ? currentUser.getId() : null;
        return diagnosisService.streamDiagnosis(id, userId);
    }

    @PostMapping("/faults/{id}/publish-article")
    public ResponseEntity<?> publishFaultAsArticle(
            @PathVariable Long id,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "请先登录"));
        }
        return ResponseEntity.ok(diagnosisService.publishFaultAsArticle(id, currentUser.getId()));
    }

    @GetMapping("/faults/{id}/report.pdf")
    public ResponseEntity<byte[]> exportFaultReportPdf(@PathVariable Long id) {
        byte[] pdfBytes = diagnosisService.exportFaultReportPdf(id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"iot-fault-" + id + ".pdf\"")
                .body(pdfBytes);
    }

    @PostMapping("/diagnose/modbus")
    public ResponseEntity<?> diagnoseModbus(@RequestBody Map<String, Object> body) {
        String hexFrame = body != null && body.get("hexFrame") != null ? String.valueOf(body.get("hexFrame")) : "";
        return ResponseEntity.ok(diagnosticTool.analyzeModbusRtuFrame(hexFrame));
    }

    @PostMapping("/diagnose/mqtt")
    public ResponseEntity<?> diagnoseMqtt(@RequestBody Map<String, Object> body) {
        String topicFilter = body != null && body.get("topicFilter") != null ? String.valueOf(body.get("topicFilter")) : "";
        String publishTopic = body != null && body.get("publishTopic") != null ? String.valueOf(body.get("publishTopic")) : "";
        Integer keepAliveSec = body != null && body.get("keepAliveSec") instanceof Number n ? n.intValue() : null;
        Integer qos = body != null && body.get("qos") instanceof Number n ? n.intValue() : null;
        Boolean cleanSession = body != null && body.get("cleanSession") instanceof Boolean b ? b : null;
        return ResponseEntity.ok(diagnosticTool.analyzeMqttSessionAndTopic(
                topicFilter, publishTopic, keepAliveSec, qos, cleanSession));
    }

    @PostMapping("/diagnose/coap")
    public ResponseEntity<?> diagnoseCoap(@RequestBody Map<String, Object> body) {
        String hexPacket = body != null && body.get("hexPacket") != null ? String.valueOf(body.get("hexPacket")) : "";
        return ResponseEntity.ok(diagnosticTool.analyzeCoapPacket(hexPacket));
    }
}

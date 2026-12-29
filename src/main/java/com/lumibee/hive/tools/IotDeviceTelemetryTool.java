package com.lumibee.hive.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * 物联网设备遥测与未关闭故障工单查询工具。
 */
public class IotDeviceTelemetryTool {

    @FunctionalInterface
    public interface TelemetryLookup {
        String lookup(String deviceId);
    }

    private final TelemetryLookup lookup;

    public IotDeviceTelemetryTool(TelemetryLookup lookup) {
        this.lookup = lookup;
    }

    @Tool(description = "Query online status, latest telemetry metrics, and recent fault events for an IoT edge device by deviceId")
    public String queryDeviceTelemetry(
            @ToolParam(description = "IoT device identifier, e.g. gw-stm32-rs485-01, node-esp32-env-02, gw-coap-bridge-03") String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return "deviceId 不能为空";
        }
        return lookup != null ? lookup.lookup(deviceId.trim()) : "设备遥测服务尚未初始化";
    }
}

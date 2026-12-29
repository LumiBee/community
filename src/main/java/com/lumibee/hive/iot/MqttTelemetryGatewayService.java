package com.lumibee.hive.iot;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.tools.IotProtocolDiagnosticTool;
import jakarta.annotation.PostConstruct;
import lombok.extern.log4j.Log4j2;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 物联网端-边-云遥测网关服务：
 * 1. 当启用外部 MQTT Broker 时自动订阅 iot/+/telemetry 并下行 iot/{deviceId}/cmd
 * 2. 未连接 Broker 时默认以内存/MySQL 仿真模式持续驱动 3 个演示节点，保障离线答辩可实时演示
 */
@Service
@Log4j2
public class MqttTelemetryGatewayService {

    public static final String TELEMETRY_TOPIC = "iot/+/telemetry";
    private static final int MAX_RECENT_LOGS = 200;
    private static final int MAX_RECENT_FAULTS = 100;

    private final ObjectProvider<MqttClient> mqttClientProvider;
    private final ObjectProvider<IotDeviceMapper> deviceMapperProvider;
    private final ObjectProvider<IotTelemetryLogMapper> telemetryMapperProvider;
    private final ObjectProvider<IotFaultEventMapper> faultMapperProvider;
    private final IotAnomalyDetector anomalyDetector;
    private final ObjectMapper objectMapper;
    private final boolean inMemoryDemoEnabled;

    private final Map<String, IotDevice> deviceCache = new ConcurrentHashMap<>();
    private final Deque<IotTelemetryLog> recentTelemetry = new ConcurrentLinkedDeque<>();
    private final Map<Long, IotFaultEvent> faultCache = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final AtomicLong localFaultIdSeq = new AtomicLong(1);
    private final AtomicLong localLogIdSeq = new AtomicLong(1);

    public MqttTelemetryGatewayService(
            ObjectProvider<MqttClient> mqttClientProvider,
            ObjectProvider<IotDeviceMapper> deviceMapperProvider,
            ObjectProvider<IotTelemetryLogMapper> telemetryMapperProvider,
            ObjectProvider<IotFaultEventMapper> faultMapperProvider,
            IotAnomalyDetector anomalyDetector,
            ObjectMapper objectMapper,
            @Value("${iot.simulator.in-memory.enabled:true}") boolean inMemoryDemoEnabled) {
        this.mqttClientProvider = mqttClientProvider;
        this.deviceMapperProvider = deviceMapperProvider;
        this.telemetryMapperProvider = telemetryMapperProvider;
        this.faultMapperProvider = faultMapperProvider;
        this.anomalyDetector = anomalyDetector;
        this.objectMapper = objectMapper;
        this.inMemoryDemoEnabled = inMemoryDemoEnabled;
    }

    @PostConstruct
    public void init() {
        seedDefaultDevices();
        subscribeMqttIfConnected();
    }

    private void seedDefaultDevices() {
        LocalDateTime now = LocalDateTime.now();
        List<IotDevice> defaults = List.of(
                createSeedDevice("gw-stm32-rs485-01", "STM32 RS-485 采集网关", "MODBUS_RTU", "fw-2.4.1", -58, 25.4, 52.0, 128, now),
                createSeedDevice("node-esp32-env-02", "ESP32 环境监测节点", "MQTT", "fw-3.1.0", -64, 24.1, 49.5, 168, now),
                createSeedDevice("gw-coap-bridge-03", "CoAP 低功耗桥接节点", "COAP", "fw-1.8.3", -72, 26.2, 55.3, 96, now));

        IotDeviceMapper mapper = deviceMapperProvider != null ? deviceMapperProvider.getIfAvailable() : null;
        for (IotDevice seed : defaults) {
            if (mapper != null) {
                try {
                    IotDevice existing = mapper.selectOne(
                            new LambdaQueryWrapper<IotDevice>().eq(IotDevice::getDeviceId, seed.getDeviceId()));
                    if (existing != null) {
                        deviceCache.put(existing.getDeviceId(), existing);
                        continue;
                    }
                    mapper.insert(seed);
                } catch (Exception e) {
                    log.debug("初始化物联网设备台账跳过DB写入（使用内存模式）: {}", e.getMessage());
                }
            }
            deviceCache.put(seed.getDeviceId(), seed);
        }
    }

    private IotDevice createSeedDevice(
            String id, String name, String protocol, String fw,
            int rssi, double temp, double hum, int heapKb, LocalDateTime now) {
        IotDevice d = new IotDevice();
        d.setDeviceId(id);
        d.setDeviceName(name);
        d.setProtocol(protocol);
        d.setStatus("ONLINE");
        d.setFirmwareVersion(fw);
        d.setLastRssi(rssi);
        d.setLastTempC(temp);
        d.setLastHumidityPct(hum);
        d.setLastHeapKb(heapKb);
        d.setLastCrcErrorRate(0.0);
        d.setLastPacketLossPct(0.0);
        d.setLastHeartbeatAt(now);
        d.setGmtCreate(now);
        d.setGmtModified(now);
        return d;
    }

    private void subscribeMqttIfConnected() {
        MqttClient client = mqttClientProvider != null ? mqttClientProvider.getIfAvailable() : null;
        if (client == null || !client.isConnected()) {
            return;
        }
        try {
            client.subscribe(TELEMETRY_TOPIC, 1, (topic, msg) -> {
                String payload = new String(msg.getPayload(), StandardCharsets.UTF_8);
                handleIncomingMqttJson(topic, payload);
            });
            log.info("已订阅 MQTT 遥测主题: {}", TELEMETRY_TOPIC);
        } catch (Exception e) {
            log.warn("订阅 MQTT 遥测主题失败: {}", e.getMessage());
        }
    }

    void handleIncomingMqttJson(String topic, String json) {
        try {
            JsonNode node = objectMapper.readTree(json);
            String[] parts = topic.split("/");
            String deviceId = node.path("deviceId").asText(parts.length >= 2 ? parts[1] : "unknown");
            IotTelemetryLog logEntry = new IotTelemetryLog();
            logEntry.setDeviceId(deviceId);
            logEntry.setProtocol(node.path("protocol").asText("MQTT"));
            if (node.has("temperatureC")) logEntry.setTemperatureC(node.path("temperatureC").asDouble());
            if (node.has("humidityPct")) logEntry.setHumidityPct(node.path("humidityPct").asDouble());
            if (node.has("rssiDbm")) logEntry.setRssiDbm(node.path("rssiDbm").asInt());
            if (node.has("freeHeapKb")) logEntry.setFreeHeapKb(node.path("freeHeapKb").asInt());
            if (node.has("crcErrorRate")) logEntry.setCrcErrorRate(node.path("crcErrorRate").asDouble());
            if (node.has("packetLossPct")) logEntry.setPacketLossPct(node.path("packetLossPct").asDouble());
            if (node.has("reconnectCount")) logEntry.setReconnectCount(node.path("reconnectCount").asInt());
            if (node.has("rawFrameHex")) logEntry.setRawFrameHex(node.path("rawFrameHex").asText());
            logEntry.setRecordedAt(LocalDateTime.now());
            ingestTelemetry(logEntry);
        } catch (Exception e) {
            log.debug("解析 MQTT 遥测载荷失败: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void emitSimulatedHeartbeat() {
        if (!inMemoryDemoEnabled || emitters.isEmpty()) {
            return;
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (IotDevice d : deviceCache.values()) {
            IotTelemetryLog sample = new IotTelemetryLog();
            sample.setDeviceId(d.getDeviceId());
            sample.setProtocol(d.getProtocol());
            sample.setTemperatureC(round1(24.0 + rnd.nextDouble(-1.2, 2.5)));
            sample.setHumidityPct(round1(50.0 + rnd.nextDouble(-4.0, 5.0)));
            sample.setRssiDbm(-62 + rnd.nextInt(-8, 6));
            sample.setFreeHeapKb(Math.max(64, (d.getLastHeapKb() != null ? d.getLastHeapKb() : 128) + rnd.nextInt(-4, 5)));
            sample.setCrcErrorRate(0.0);
            sample.setPacketLossPct(round1(rnd.nextDouble(0.0, 1.5)));
            sample.setReconnectCount(0);
            sample.setRecordedAt(LocalDateTime.now());
            if ("MODBUS_RTU".equals(d.getProtocol())) {
                sample.setRawFrameHex("01 03 00 00 00 02 C4 0B");
            } else if ("COAP".equals(d.getProtocol())) {
                sample.setRawFrameHex("40 01 12 34 B3 65 6E 76");
            }
            ingestTelemetry(sample);
        }
    }

    public Map<String, Object> ingestTelemetry(IotTelemetryLog telemetry) {
        if (telemetry.getRecordedAt() == null) {
            telemetry.setRecordedAt(LocalDateTime.now());
        }
        IotTelemetryLogMapper logMapper = telemetryMapperProvider != null ? telemetryMapperProvider.getIfAvailable() : null;
        if (logMapper != null) {
            try {
                logMapper.insert(telemetry);
            } catch (Exception e) {
                log.debug("遥测写入 DB 跳过: {}", e.getMessage());
            }
        }
        if (telemetry.getId() == null) {
            telemetry.setId(localLogIdSeq.getAndIncrement());
        }
        recentTelemetry.addFirst(telemetry);
        while (recentTelemetry.size() > MAX_RECENT_LOGS) {
            recentTelemetry.pollLast();
        }

        Optional<IotFaultEvent> faultOpt = anomalyDetector.detect(telemetry);
        IotFaultEvent savedFault = null;
        if (faultOpt.isPresent()) {
            savedFault = saveFault(faultOpt.get());
        }

        IotDevice device = deviceCache.computeIfAbsent(telemetry.getDeviceId(), id -> createSeedDevice(
                id, id, telemetry.getProtocol() != null ? telemetry.getProtocol() : "MQTT", "fw-unknown",
                -65, 25.0, 50.0, 128, LocalDateTime.now()));
        device.setLastHeartbeatAt(telemetry.getRecordedAt());
        device.setLastTempC(telemetry.getTemperatureC());
        device.setLastHumidityPct(telemetry.getHumidityPct());
        device.setLastRssi(telemetry.getRssiDbm());
        device.setLastHeapKb(telemetry.getFreeHeapKb());
        device.setLastCrcErrorRate(telemetry.getCrcErrorRate());
        device.setLastPacketLossPct(telemetry.getPacketLossPct());
        device.setStatus(savedFault != null ? "FAULT" : "ONLINE");
        device.setGmtModified(LocalDateTime.now());

        IotDeviceMapper devMapper = deviceMapperProvider != null ? deviceMapperProvider.getIfAvailable() : null;
        if (devMapper != null && device.getId() != null) {
            try {
                devMapper.updateById(device);
            } catch (Exception e) {
                log.debug("设备状态更新 DB 跳过: {}", e.getMessage());
            }
        }

        Map<String, Object> eventPayload = new LinkedHashMap<>();
        eventPayload.put("device", device);
        eventPayload.put("telemetry", telemetry);
        if (savedFault != null) {
            eventPayload.put("fault", savedFault);
        }
        broadcastEvent(savedFault != null ? "fault" : "telemetry", eventPayload);
        return eventPayload;
    }

    public Map<String, Object> injectFault(String deviceId, String faultType) {
        String targetId = (deviceId == null || deviceId.isBlank()) ? "gw-stm32-rs485-01" : deviceId.trim();
        String normFault = (faultType == null || faultType.isBlank())
                ? IotAnomalyDetector.FAULT_RS485_CRC
                : faultType.trim().toUpperCase();

        // 若已接入外部 Broker，先下发真实 MQTT 控制指令
        MqttClient client = mqttClientProvider != null ? mqttClientProvider.getIfAvailable() : null;
        boolean mqttDispatched = false;
        if (client != null && client.isConnected()) {
            try {
                String cmdTopic = "iot/" + targetId + "/cmd";
                String body = objectMapper.writeValueAsString(Map.of("action", "inject_fault", "faultType", normFault));
                MqttMessage msg = new MqttMessage(body.getBytes(StandardCharsets.UTF_8));
                msg.setQos(1);
                client.publish(cmdTopic, msg);
                mqttDispatched = true;
            } catch (Exception e) {
                log.warn("MQTT 下发故障注入指令失败，回退本地仿真: {}", e.getMessage());
            }
        }

        IotTelemetryLog faultSample = new IotTelemetryLog();
        faultSample.setDeviceId(targetId);
        faultSample.setRecordedAt(LocalDateTime.now());
        IotDevice existing = deviceCache.get(targetId);
        faultSample.setProtocol(existing != null ? existing.getProtocol() : "MQTT");
        faultSample.setTemperatureC(26.5);
        faultSample.setHumidityPct(51.0);
        faultSample.setRssiDbm(-74);
        faultSample.setFreeHeapKb(120);
        faultSample.setCrcErrorRate(0.0);
        faultSample.setPacketLossPct(0.5);
        faultSample.setReconnectCount(0);

        switch (normFault) {
            case IotAnomalyDetector.FAULT_RS485_CRC -> {
                faultSample.setProtocol("MODBUS_RTU");
                faultSample.setCrcErrorRate(0.28);
                // 刻意篡改 CRC-16 末两字节以触发真实校验失败报告
                faultSample.setRawFrameHex("01 03 04 00 FA 02 10 FF EE");
            }
            case IotAnomalyDetector.FAULT_RECONNECT_STORM -> {
                faultSample.setProtocol("MQTT");
                faultSample.setReconnectCount(9);
                faultSample.setFreeHeapKb(19);
                faultSample.setRssiDbm(-89);
            }
            case IotAnomalyDetector.FAULT_COAP_PACKET_LOSS -> {
                faultSample.setProtocol("COAP");
                faultSample.setPacketLossPct(36.4);
                faultSample.setRawFrameHex("40 01 1A 2B B3 65 6E 76 FF 7B 22 74 22 3A 32 36 7D");
            }
            case IotAnomalyDetector.FAULT_SENSOR_ANOMALY -> {
                faultSample.setTemperatureC(98.4);
                faultSample.setHumidityPct(2.1);
                faultSample.setRawFrameHex("01 04 04 03 D8 00 15 00 00");
            }
            default -> throw new IllegalArgumentException("不支持的故障类型: " + normFault);
        }

        Map<String, Object> result = ingestTelemetry(faultSample);
        result.put("mqttDispatched", mqttDispatched);
        return result;
    }

    public SseEmitter subscribeStream() {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(ex -> emitters.remove(emitter));
        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .data(objectMapper.writeValueAsString(Map.of(
                            "devices", listDevices(),
                            "faults", listFaults(20)))));
        } catch (Exception e) {
            emitters.remove(emitter);
        }
        return emitter;
    }

    public List<IotDevice> listDevices() {
        List<IotDevice> list = new ArrayList<>(deviceCache.values());
        list.sort((a, b) -> a.getDeviceId().compareTo(b.getDeviceId()));
        return list;
    }

    public List<IotTelemetryLog> listTelemetry(String deviceId, int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        IotTelemetryLogMapper mapper = telemetryMapperProvider != null ? telemetryMapperProvider.getIfAvailable() : null;
        if (mapper != null) {
            try {
                LambdaQueryWrapper<IotTelemetryLog> w = new LambdaQueryWrapper<IotTelemetryLog>();
                if (deviceId != null && !deviceId.isBlank()) {
                    w.eq(IotTelemetryLog::getDeviceId, deviceId.trim());
                }
                List<IotTelemetryLog> rows = mapper.selectList(
                        w.orderByDesc(IotTelemetryLog::getRecordedAt).last("LIMIT " + safeLimit));
                if (rows != null && !rows.isEmpty()) {
                    return rows;
                }
            } catch (Exception e) {
                log.debug("查询遥测 DB 跳过: {}", e.getMessage());
            }
        }
        List<IotTelemetryLog> out = new ArrayList<>();
        for (IotTelemetryLog item : recentTelemetry) {
            if (deviceId == null || deviceId.isBlank() || deviceId.equals(item.getDeviceId())) {
                out.add(item);
                if (out.size() >= safeLimit) break;
            }
        }
        return out;
    }

    public List<IotFaultEvent> listFaults(int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        IotFaultEventMapper mapper = faultMapperProvider != null ? faultMapperProvider.getIfAvailable() : null;
        if (mapper != null) {
            try {
                List<IotFaultEvent> rows = mapper.selectList(
                        new LambdaQueryWrapper<IotFaultEvent>()
                                .orderByDesc(IotFaultEvent::getCreatedAt)
                                .orderByDesc(IotFaultEvent::getId)
                                .last("LIMIT " + safeLimit));
                if (rows != null && !rows.isEmpty()) {
                    for (IotFaultEvent f : rows) {
                        faultCache.put(f.getId(), f);
                    }
                    return rows;
                }
            } catch (Exception e) {
                log.debug("查询故障事件 DB 跳过: {}", e.getMessage());
            }
        }
        List<IotFaultEvent> list = new ArrayList<>(faultCache.values());
        list.sort((a, b) -> Long.compare(b.getId() != null ? b.getId() : 0L, a.getId() != null ? a.getId() : 0L));
        return list.size() > safeLimit ? list.subList(0, safeLimit) : list;
    }

    public IotFaultEvent getFault(long id) {
        IotFaultEvent cached = faultCache.get(id);
        if (cached != null) {
            return cached;
        }
        IotFaultEventMapper mapper = faultMapperProvider != null ? faultMapperProvider.getIfAvailable() : null;
        if (mapper != null) {
            try {
                IotFaultEvent row = mapper.selectById(id);
                if (row != null) {
                    faultCache.put(row.getId(), row);
                    return row;
                }
            } catch (Exception ignored) {
                // ignore
            }
        }
        return null;
    }

    public IotFaultEvent saveFault(IotFaultEvent fault) {
        IotFaultEventMapper mapper = faultMapperProvider != null ? faultMapperProvider.getIfAvailable() : null;
        if (mapper != null) {
            try {
                if (fault.getId() == null) {
                    mapper.insert(fault);
                } else {
                    mapper.updateById(fault);
                }
            } catch (Exception e) {
                log.debug("保存故障事件 DB 跳过: {}", e.getMessage());
            }
        }
        if (fault.getId() == null) {
            fault.setId(localFaultIdSeq.getAndIncrement());
        }
        faultCache.put(fault.getId(), fault);
        if (faultCache.size() > MAX_RECENT_FAULTS) {
            Long oldestKey = Collections.min(faultCache.keySet());
            faultCache.remove(oldestKey);
        }
        return fault;
    }

    public String describeDeviceForAgent(String deviceId) {
        IotDevice d = deviceCache.get(deviceId);
        if (d == null) {
            return "未找到设备: " + deviceId + "。当前在线节点：" + String.join(", ", deviceCache.keySet());
        }
        List<IotFaultEvent> faults = listFaults(20).stream()
                .filter(f -> deviceId.equals(f.getDeviceId()))
                .limit(3)
                .toList();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("设备 %s (%s) 状态=%s, 协议=%s, 固件=%s, RSSI=%sdBm, 温度=%s℃, 湿度=%s%%, 可用堆=%sKB, CRC错率=%.1f%%, 丢包率=%.1f%%",
                d.getDeviceId(), d.getDeviceName(), d.getStatus(), d.getProtocol(), d.getFirmwareVersion(),
                d.getLastRssi(), d.getLastTempC(), d.getLastHumidityPct(), d.getLastHeapKb(),
                (d.getLastCrcErrorRate() != null ? d.getLastCrcErrorRate() * 100 : 0.0),
                (d.getLastPacketLossPct() != null ? d.getLastPacketLossPct() : 0.0)));
        if (!faults.isEmpty()) {
            sb.append("\n最近故障事件:\n");
            for (IotFaultEvent f : faults) {
                sb.append(String.format("- [#%d] %s (%s): %s\n", f.getId(), f.getFaultType(), f.getSeverity(), f.getSummary()));
            }
        }
        return sb.toString();
    }

    private void broadcastEvent(String eventName, Object payload) {
        if (emitters.isEmpty()) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(json));
            } catch (Exception e) {
                emitters.remove(emitter);
            }
        }
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}

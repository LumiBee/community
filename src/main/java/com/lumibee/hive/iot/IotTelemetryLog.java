package com.lumibee.hive.iot;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("iot_telemetry_logs")
public class IotTelemetryLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String deviceId;

    private String protocol;

    private Double temperatureC;

    private Double humidityPct;

    private Integer rssiDbm;

    private Integer freeHeapKb;

    private Double crcErrorRate;

    private Double packetLossPct;

    private Integer reconnectCount;

    private String rawFrameHex;

    private LocalDateTime recordedAt;
}

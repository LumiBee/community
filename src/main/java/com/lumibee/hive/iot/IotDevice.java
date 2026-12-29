package com.lumibee.hive.iot;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("iot_devices")
public class IotDevice {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String deviceId;

    private String deviceName;

    private String protocol;

    private String status;

    private String firmwareVersion;

    private Integer lastRssi;

    private Double lastTempC;

    private Double lastHumidityPct;

    private Integer lastHeapKb;

    private Double lastCrcErrorRate;

    private Double lastPacketLossPct;

    private LocalDateTime lastHeartbeatAt;

    private LocalDateTime gmtCreate;

    private LocalDateTime gmtModified;
}

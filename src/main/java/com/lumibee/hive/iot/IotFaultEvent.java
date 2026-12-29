package com.lumibee.hive.iot;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("iot_fault_events")
public class IotFaultEvent {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String deviceId;

    private String faultType;

    private String severity;

    private String summary;

    private String rawFrameHex;

    private String diagnosticJson;

    private String suggestedRagQuery;

    private String aiDiagnosis;

    private String status;

    private Integer publishedArticleId;

    private LocalDateTime createdAt;

    private LocalDateTime resolvedAt;
}

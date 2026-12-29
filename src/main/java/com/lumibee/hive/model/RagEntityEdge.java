package com.lumibee.hive.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("rag_entity_edges")
public class RagEntityEdge {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String sourceEntity;

    private String relation;

    private String targetEntity;

    private String sourceFilename;

    private String docType;

    private String parentKey;

    private Double weight;

    private LocalDateTime gmtCreate;
}

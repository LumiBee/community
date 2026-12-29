package com.lumibee.hive.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("rag_entity_stats")
public class RagEntityStats {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String docType;

    private String entity;

    private Integer docFreq;

    private Integer totalDocs;

    private LocalDateTime gmtModified;
}

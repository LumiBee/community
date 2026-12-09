package com.lumibee.hive.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("knowledge_documents")
public class KnowledgeDocument {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String sourceName;

    /**
     * pdf | article
     */
    private String docType;

    private Integer articleId;

    private Integer chunkCount;

    /**
     * JSON array of VectorStore document IDs for precise deletion/overwrite
     */
    private String chunkIds;

    private Long fileSize;

    private String embeddingModel;

    private String splitterVersion;

    private LocalDateTime gmtCreate;

    private LocalDateTime gmtModified;
}

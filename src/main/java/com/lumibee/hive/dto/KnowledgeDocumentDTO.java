package com.lumibee.hive.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeDocumentDTO {
    private Long id;
    private String sourceName;
    private String docType;
    private Integer articleId;
    private Integer chunkCount;
    private Long fileSize;
    private String embeddingModel;
    private String splitterVersion;
    private LocalDateTime gmtCreate;
    private LocalDateTime gmtModified;
}

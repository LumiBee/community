package com.lumibee.hive.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("rag_parent_chunks")
public class RagParentChunk {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String parentKey;

    private Long userId;

    private String docType;

    private String sourceFilename;

    private Integer articleId;

    private String sectionTitle;

    private Integer pageNumber;

    private Integer chunkOrder;

    private String content;

    private LocalDateTime gmtCreate;
}

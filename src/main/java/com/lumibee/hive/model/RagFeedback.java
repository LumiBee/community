package com.lumibee.hive.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("rag_feedback")
public class RagFeedback {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String conversationId;

    private Integer messageIndex;

    private String rating;

    private String comment;

    private String queryText;

    private String answerExcerpt;

    private String citationsJson;

    private LocalDateTime gmtCreate;
}

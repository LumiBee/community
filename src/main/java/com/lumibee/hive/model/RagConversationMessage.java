package com.lumibee.hive.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("rag_conversation_messages")
public class RagConversationMessage {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String sessionKey;

    private Long userId;

    private String conversationId;

    private String assistantType;

    private String role;

    private String content;

    private String rewrittenQuery;

    private String citationsJson;

    private LocalDateTime gmtCreate;
}

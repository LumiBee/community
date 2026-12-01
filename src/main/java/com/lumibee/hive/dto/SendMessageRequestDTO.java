package com.lumibee.hive.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class SendMessageRequestDTO {
    private Long receiverId;
    private String receiverName;

    @NotBlank(message = "消息内容不能为空")
    @Size(max = 2000, message = "单条私信不能超过2000字")
    private String content;
}

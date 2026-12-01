package com.lumibee.hive.dto;

import java.time.LocalDateTime;

import lombok.Data;

@Data
public class ConversationDTO {
    private Long peerId;
    private String peerName;
    private String peerAvatar;
    private String lastMessage;
    private LocalDateTime lastMessageTime;
    private long unreadCount;
}

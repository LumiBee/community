package com.lumibee.hive.service;

import java.util.List;

import com.lumibee.hive.dto.ConversationDTO;
import com.lumibee.hive.dto.MessageDTO;

public interface MessageService {
    MessageDTO sendMessage(Long senderId, Long receiverId, String receiverName, String content);

    List<ConversationDTO> getConversations(Long userId);

    List<MessageDTO> getConversationMessages(Long userId, Long peerId);

    void markConversationAsRead(Long userId, Long peerId);

    long countUnread(Long userId);

    boolean deleteMessage(Long messageId, Long userId);
}

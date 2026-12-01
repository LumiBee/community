package com.lumibee.hive.service.impl;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.lumibee.hive.dto.ConversationDTO;
import com.lumibee.hive.dto.MessageDTO;
import com.lumibee.hive.mapper.PrivateMessageMapper;
import com.lumibee.hive.model.PrivateMessage;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.MessageService;
import com.lumibee.hive.service.UserService;

@Service
public class MessageServiceImpl implements MessageService {

    @Autowired
    private PrivateMessageMapper privateMessageMapper;

    @Autowired
    private UserService userService;

    @Override
    @Transactional
    public MessageDTO sendMessage(Long senderId, Long receiverId, String receiverName, String content) {
        if (senderId == null) {
            throw new IllegalArgumentException("发送者不能为空");
        }
        String trimmed = content == null ? "" : content.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("消息内容不能为空");
        }

        User receiver = null;
        if (receiverId != null) {
            receiver = userService.selectById(receiverId);
        } else if (receiverName != null && !receiverName.isBlank()) {
            receiver = userService.selectByName(receiverName.trim());
        }
        if (receiver == null) {
            throw new IllegalArgumentException("目标用户不存在");
        }
        if (Objects.equals(senderId, receiver.getId())) {
            throw new IllegalArgumentException("不能给自己发送私信");
        }

        // 仅允许向已关注用户发起私信；若双方已有历史会话则允许直接回复
        // 注意：userService.isFollowing(followerId, targetUserId) 表示 followerId 是否关注了 targetUserId
        boolean isFollowing = userService.isFollowing(senderId, receiver.getId());
        if (!isFollowing && privateMessageMapper.countConversationMessages(senderId, receiver.getId()) <= 0) {
            throw new IllegalArgumentException("仅支持向已关注的用户发起私信");
        }

        User sender = userService.selectById(senderId);

        PrivateMessage entity = new PrivateMessage();
        entity.setSenderId(senderId);
        entity.setReceiverId(receiver.getId());
        entity.setContent(trimmed);
        entity.setIsRead(0);
        entity.setGmtCreate(LocalDateTime.now());
        entity.setDeleted(0);
        privateMessageMapper.insert(entity);

        return toMessageDTO(entity, sender, receiver);
    }

    @Override
    public List<ConversationDTO> getConversations(Long userId) {
        if (userId == null) {
            return Collections.emptyList();
        }
        List<PrivateMessage> allMessages = privateMessageMapper.selectUserMessages(userId);
        if (allMessages == null || allMessages.isEmpty()) {
            return Collections.emptyList();
        }

        Map<Long, ConversationDTO> conversationMap = new LinkedHashMap<>();
        for (PrivateMessage msg : allMessages) {
            Long peerId = Objects.equals(msg.getSenderId(), userId) ? msg.getReceiverId() : msg.getSenderId();
            ConversationDTO dto = conversationMap.get(peerId);
            if (dto == null) {
                dto = new ConversationDTO();
                dto.setPeerId(peerId);
                dto.setLastMessage(msg.getContent());
                dto.setLastMessageTime(msg.getGmtCreate());
                dto.setUnreadCount(0);
                conversationMap.put(peerId, dto);
            }
            if (Objects.equals(msg.getReceiverId(), userId) && Objects.equals(msg.getIsRead(), 0)) {
                dto.setUnreadCount(dto.getUnreadCount() + 1);
            }
        }

        List<Long> peerIds = new ArrayList<>(conversationMap.keySet());
        List<User> peers = userService.selectByIds(peerIds);
        Map<Long, User> userMap = new HashMap<>();
        if (peers != null) {
            for (User u : peers) {
                userMap.put(u.getId(), u);
            }
        }

        for (ConversationDTO dto : conversationMap.values()) {
            User peer = userMap.get(dto.getPeerId());
            if (peer != null) {
                dto.setPeerName(peer.getName());
                dto.setPeerAvatar(peer.getAvatarUrl());
            } else {
                dto.setPeerName("已注销用户");
            }
        }

        return new ArrayList<>(conversationMap.values());
    }

    @Override
    @Transactional
    public List<MessageDTO> getConversationMessages(Long userId, Long peerId) {
        if (userId == null || peerId == null) {
            return Collections.emptyList();
        }
        privateMessageMapper.markConversationAsRead(userId, peerId);
        List<PrivateMessage> messages = privateMessageMapper.selectConversationMessages(userId, peerId);
        if (messages == null || messages.isEmpty()) {
            return Collections.emptyList();
        }

        User currentUser = userService.selectById(userId);
        User peerUser = userService.selectById(peerId);
        List<MessageDTO> result = new ArrayList<>(messages.size());
        for (PrivateMessage msg : messages) {
            boolean fromCurrent = Objects.equals(msg.getSenderId(), userId);
            result.add(toMessageDTO(msg, fromCurrent ? currentUser : peerUser, fromCurrent ? peerUser : currentUser));
        }
        return result;
    }

    @Override
    public void markConversationAsRead(Long userId, Long peerId) {
        if (userId != null && peerId != null) {
            privateMessageMapper.markConversationAsRead(userId, peerId);
        }
    }

    @Override
    public long countUnread(Long userId) {
        if (userId == null) {
            return 0;
        }
        return privateMessageMapper.countUnreadByUserId(userId);
    }

    @Override
    @Transactional
    public boolean deleteMessage(Long messageId, Long userId) {
        PrivateMessage msg = privateMessageMapper.selectById(messageId);
        if (msg == null) {
            return false;
        }
        if (!Objects.equals(msg.getSenderId(), userId) && !Objects.equals(msg.getReceiverId(), userId)) {
            throw new SecurityException("无权删除该私信");
        }
        return privateMessageMapper.deleteById(messageId) > 0;
    }

    private MessageDTO toMessageDTO(PrivateMessage msg, User sender, User receiver) {
        MessageDTO dto = new MessageDTO();
        dto.setId(msg.getId());
        dto.setSenderId(msg.getSenderId());
        dto.setSenderName(sender != null ? sender.getName() : "未知用户");
        dto.setSenderAvatar(sender != null ? sender.getAvatarUrl() : null);
        dto.setReceiverId(msg.getReceiverId());
        dto.setReceiverName(receiver != null ? receiver.getName() : "未知用户");
        dto.setReceiverAvatar(receiver != null ? receiver.getAvatarUrl() : null);
        dto.setContent(msg.getContent());
        dto.setRead(Objects.equals(msg.getIsRead(), 1));
        dto.setGmtCreate(msg.getGmtCreate());
        return dto;
    }
}

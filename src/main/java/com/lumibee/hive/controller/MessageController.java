package com.lumibee.hive.controller;

import java.security.Principal;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.lumibee.hive.dto.ConversationDTO;
import com.lumibee.hive.dto.MessageDTO;
import com.lumibee.hive.dto.SendMessageRequestDTO;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.MessageService;
import com.lumibee.hive.service.UserService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/messages")
@Tag(name = "站内私信", description = "用户间私信会话、消息收发与未读状态管理")
public class MessageController {

    @Autowired
    private MessageService messageService;

    @Autowired
    private UserService userService;

    @GetMapping("/conversations")
    @Operation(summary = "获取会话列表", description = "获取当前用户的私信会话列表及未读数")
    public ResponseEntity<List<ConversationDTO>> getConversations(@AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(messageService.getConversations(currentUser.getId()));
    }

    @GetMapping("/conversation/{peerId}")
    @Operation(summary = "获取会话消息记录", description = "获取与指定用户的私信历史并自动标为已读")
    public ResponseEntity<List<MessageDTO>> getConversationMessages(
            @Parameter(description = "对方用户ID") @PathVariable Long peerId,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(messageService.getConversationMessages(currentUser.getId(), peerId));
    }

    @PostMapping("/send")
    @Operation(summary = "发送私信", description = "向指定用户（按ID或用户名）发送一条站内私信")
    public ResponseEntity<?> sendMessage(
            @Valid @RequestBody SendMessageRequestDTO request,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        try {
            MessageDTO created = messageService.sendMessage(
                    currentUser.getId(),
                    request.getReceiverId(),
                    request.getReceiverName(),
                    request.getContent());
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    @PutMapping("/read/{peerId}")
    @Operation(summary = "标记会话已读", description = "将来自指定用户的未读私信标记为已读")
    public ResponseEntity<Void> markAsRead(
            @Parameter(description = "对方用户ID") @PathVariable Long peerId,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        messageService.markConversationAsRead(currentUser.getId(), peerId);
        return ResponseEntity.ok().build();
    }

    @GetMapping("/unread-count")
    @Operation(summary = "获取未读私信总数", description = "统计当前用户所有未读站内私信数量")
    public ResponseEntity<Map<String, Long>> getUnreadCount(@AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(Map.of("unreadCount", messageService.countUnread(currentUser.getId())));
    }

    @DeleteMapping("/{messageId}")
    @Operation(summary = "删除私信", description = "删除自己参与的单条站内私信")
    public ResponseEntity<Void> deleteMessage(
            @Parameter(description = "消息ID") @PathVariable Long messageId,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService.getCurrentUserFromPrincipal(principal);
        if (currentUser == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        try {
            boolean deleted = messageService.deleteMessage(messageId, currentUser.getId());
            return deleted ? ResponseEntity.ok().build() : ResponseEntity.notFound().build();
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
    }
}

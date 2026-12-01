package com.lumibee.hive.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.lumibee.hive.dto.ConversationDTO;
import com.lumibee.hive.dto.MessageDTO;
import com.lumibee.hive.mapper.PrivateMessageMapper;
import com.lumibee.hive.model.PrivateMessage;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.UserService;

@ExtendWith(MockitoExtension.class)
class MessageServiceImplTest {

    @Mock
    private PrivateMessageMapper privateMessageMapper;

    @Mock
    private UserService userService;

    @InjectMocks
    private MessageServiceImpl messageService;

    private User alice;
    private User bob;

    @BeforeEach
    void setUp() {
        alice = new User();
        alice.setId(1L);
        alice.setName("alice");
        alice.setAvatarUrl("/avatar/alice.png");

        bob = new User();
        bob.setId(2L);
        bob.setName("bob");
        bob.setAvatarUrl("/avatar/bob.png");
    }

    @Test
    void sendMessageByUsernameShouldSucceed() {
        when(userService.selectByName("bob")).thenReturn(bob);
        when(userService.isFollowing(1L, 2L)).thenReturn(true);
        when(userService.selectById(1L)).thenReturn(alice);
        when(privateMessageMapper.insert(any(PrivateMessage.class))).thenAnswer(inv -> {
            PrivateMessage msg = inv.getArgument(0);
            msg.setId(100L);
            return 1;
        });

        MessageDTO dto = messageService.sendMessage(1L, null, "bob", "  你好 Bob  ");

        assertEquals(100L, dto.getId());
        assertEquals("alice", dto.getSenderName());
        assertEquals("bob", dto.getReceiverName());
        assertEquals("你好 Bob", dto.getContent());
        verify(privateMessageMapper).insert(any(PrivateMessage.class));
    }

    @Test
    void sendMessageToUnfollowedUserWithoutHistoryShouldThrow() {
        when(userService.selectById(2L)).thenReturn(bob);
        when(userService.isFollowing(1L, 2L)).thenReturn(false);
        when(privateMessageMapper.countConversationMessages(1L, 2L)).thenReturn(0L);

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> messageService.sendMessage(1L, 2L, null, "陌生人消息"));
        assertTrue(ex.getMessage().contains("仅支持向已关注的用户发起私信"));
    }

    @Test
    void replyInExistingConversationWithoutFollowingShouldSucceed() {
        when(userService.selectById(2L)).thenReturn(bob);
        when(userService.isFollowing(1L, 2L)).thenReturn(false);
        when(privateMessageMapper.countConversationMessages(1L, 2L)).thenReturn(1L);
        when(userService.selectById(1L)).thenReturn(alice);
        when(privateMessageMapper.insert(any(PrivateMessage.class))).thenAnswer(inv -> {
            PrivateMessage msg = inv.getArgument(0);
            msg.setId(101L);
            return 1;
        });

        MessageDTO dto = messageService.sendMessage(1L, 2L, null, "收到，谢谢！");
        assertEquals(101L, dto.getId());
        assertEquals("收到，谢谢！", dto.getContent());
    }

    @Test
    void sendMessageToSelfShouldThrow() {
        when(userService.selectById(1L)).thenReturn(alice);
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> messageService.sendMessage(1L, 1L, null, "hello"));
        assertTrue(ex.getMessage().contains("不能给自己发送私信"));
    }

    @Test
    void getConversationsShouldAggregateUnreadCounts() {
        PrivateMessage m1 = new PrivateMessage();
        m1.setId(10L);
        m1.setSenderId(2L);
        m1.setReceiverId(1L);
        m1.setContent("第二条未读");
        m1.setIsRead(0);
        m1.setGmtCreate(LocalDateTime.now());

        PrivateMessage m2 = new PrivateMessage();
        m2.setId(9L);
        m2.setSenderId(2L);
        m2.setReceiverId(1L);
        m2.setContent("第一条未读");
        m2.setIsRead(0);
        m2.setGmtCreate(LocalDateTime.now().minusMinutes(5));

        when(privateMessageMapper.selectUserMessages(1L)).thenReturn(List.of(m1, m2));
        when(userService.selectByIds(List.of(2L))).thenReturn(List.of(bob));

        List<ConversationDTO> conversations = messageService.getConversations(1L);
        assertEquals(1, conversations.size());
        assertEquals("bob", conversations.get(0).getPeerName());
        assertEquals("第二条未读", conversations.get(0).getLastMessage());
        assertEquals(2L, conversations.get(0).getUnreadCount());
    }

    @Test
    void deleteMessageByUnrelatedUserShouldThrowSecurityException() {
        PrivateMessage msg = new PrivateMessage();
        msg.setId(50L);
        msg.setSenderId(1L);
        msg.setReceiverId(2L);
        when(privateMessageMapper.selectById(50L)).thenReturn(msg);

        assertThrows(SecurityException.class, () -> messageService.deleteMessage(50L, 999L));
    }
}

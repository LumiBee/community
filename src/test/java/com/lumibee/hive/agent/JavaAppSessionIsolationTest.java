package com.lumibee.hive.agent;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JavaAppSessionIsolationTest {

    private JavaApp createJavaApp() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultAdvisors(any(org.springframework.ai.chat.client.advisor.api.Advisor[].class)))
                .thenReturn(builder);
        when(builder.build()).thenReturn(mock(ChatClient.class));
        return new JavaApp(builder, new ByteArrayResource("Java 导师提示词".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void isolatesConversationMemoryKeysAcrossUsersAndAnonymousBlankSessions() {
        JavaApp app = createJavaApp();

        String u1 = app.resolveScopedConversationId(101L, "conv-1");
        String u2 = app.resolveScopedConversationId(202L, "conv-1");
        assertNotEquals(u1, u2);
        assertEquals("user:101:conv-1", u1);
        assertEquals("user:202:conv-1", u2);

        String u1Default = app.resolveScopedConversationId(101L, null);
        String u2Default = app.resolveScopedConversationId(202L, "  ");
        assertNotEquals(u1Default, u2Default);

        String anonA = app.resolveScopedConversationId(null, null);
        String anonB = app.resolveScopedConversationId(null, "");
        assertTrue(anonA.startsWith("anon:"));
        assertTrue(anonB.startsWith("anon:"));
        assertNotEquals(anonA, anonB);
    }
}

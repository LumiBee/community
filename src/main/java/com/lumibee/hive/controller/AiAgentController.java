package com.lumibee.hive.controller;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.lumibee.hive.agent.BeeManus;
import com.lumibee.hive.agent.JavaApp;
import com.lumibee.hive.model.User;
import com.lumibee.hive.service.RagConversationService;
import com.lumibee.hive.service.UserService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.RequestParam;
import java.security.Principal;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;

@RestController
@RequestMapping("/ai")
@Tag(name = "AI agent 服务", description = "AI agent 相关的 API 接口")
public class AiAgentController {

    @Resource
    private JavaApp javaApp;

    @Resource
    private ToolCallback[] allTools;

    @Autowired
    private ChatModel chatModel;

    @Autowired(required = false)
    private UserService userService;

    @Autowired(required = false)
    private ObjectProvider<RagConversationService> ragConversationServiceProvider;

    @GetMapping("/java_guider/chat/sync")
    @Operation(summary = "Java指导同步对话", description = "与Java指导AI进行同步对话")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "对话成功")
    })
    public String doChatWithJavaGuider(
            @Parameter(description = "对话消息") String message,
            @Parameter(description = "会话ID") String conversationId,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService != null ? userService.getCurrentUserFromPrincipal(principal) : null;
        Long userId = currentUser != null ? currentUser.getId() : null;
        return javaApp.doChatSync(message, conversationId, userId);
    }

    @GetMapping(value = "/iot_advisor/chat/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "物联网固件与协议顾问SSE对话", description = "与物联网嵌入式与协议顾问进行SSE流式对话")
    public SseEmitter doChatWithIotAdvisor(
            @Parameter(description = "对话消息") String message,
            @Parameter(description = "会话ID") String conversationId,
            @AuthenticationPrincipal Principal principal,
            HttpServletResponse response) {
        if (response != null) {
            response.setHeader("X-Accel-Buffering", "no");
            response.setHeader("Cache-Control", "no-cache");
        }
        User currentUser = userService != null ? userService.getCurrentUserFromPrincipal(principal) : null;
        Long userId = currentUser != null ? currentUser.getId() : null;
        return javaApp.doChatStream(message, conversationId, userId);
    }

    @GetMapping(value = "/java_guider/chat/sse/emitter", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "兼容旧版SSE顾问对话路由", description = "转发至物联网嵌入式与协议顾问SSE流式对话")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "对话成功")
    })
    public SseEmitter doChatWithSseEmitter(
            @Parameter(description = "对话消息") String message,
            @Parameter(description = "会话ID") String conversationId,
            @AuthenticationPrincipal Principal principal,
            HttpServletResponse response) {
        return doChatWithIotAdvisor(message, conversationId, principal, response);
    }

    @GetMapping(value = "/manus/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Manus对话", description = "与Manus AI进行对话")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "对话成功")
    })
    public SseEmitter doChatWithManus(
            @Parameter(description = "对话消息") String message,
            @RequestParam(value = "conversationId", required = false) String conversationId,
            @AuthenticationPrincipal Principal principal) {
        User currentUser = userService != null ? userService.getCurrentUserFromPrincipal(principal) : null;
        Long userId = currentUser != null ? currentUser.getId() : null;
        BeeManus beeManus = new BeeManus(allTools, chatModel);
        RagConversationService convService = ragConversationServiceProvider != null
                ? ragConversationServiceProvider.getIfAvailable()
                : null;
        if (convService != null && conversationId != null && !conversationId.isBlank()) {
            String sessionKey = convService.buildSessionKey(userId, conversationId);
            beeManus.loadHistory(convService.getRecentTurns(sessionKey, 4));
            beeManus.onTurnCompleted(answer -> convService.appendTurn(
                    userId, conversationId, "manus", message, answer, null, List.of()));
        }
        return beeManus.runStream(message, userId);
    }
}

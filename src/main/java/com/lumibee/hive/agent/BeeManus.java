package com.lumibee.hive.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;

import com.lumibee.hive.advisors.MyLoggerAdvisor;

public class BeeManus extends ToolCallAgent {

    public BeeManus(ToolCallback[] allTools, ChatModel dashscopeChatModel) {
        super(allTools);
        this.setName("beeManus");
        String SYSTEM_PROMPT = """
                你是 LumiBee Hive 社区的通用 AI 智能助手 BeeManus，默认使用简洁、清晰的中文回答问题。
                - 对于日常问答、概念解释、代码编写、文章大纲、润色总结等不需要外部工具的任务，请直接给出高质量回复，不要调用任何工具。
                - 当用户询问其个人知识库、上传文档、历史笔记时，优先调用 searchPersonalKnowledgeBase 工具检索；当用户查找社区公开博客或站内教程时，调用 searchCommunityArticles 工具。
                - 当用户提供 Modbus-RTU 十六进制报文做 CRC16 校验/帧解码，或咨询 MQTT 主题通配符匹配与 KeepAlive/QoS/CleanSession 断线排障时，优先调用 diagnoseModbusRtuFrame 或 diagnoseMqttSessionAndTopic 工具进行精确诊断。
                - 仅当用户明确要求查询实时信息（如天气、联网搜索、时间）或生成文件/PDF 时，才调用对应工具。
                - 排版要求：使用清晰的 Markdown 标题、分点列表或代码块，禁止生成 Markdown 表格。
                """;
        this.setSystemPrompt(SYSTEM_PROMPT);
        String NEXT_STEP_PROMPT = """
                请根据上一步工具返回的结果，用清晰的中文直接总结回答用户的问题；如果已经满足用户需求，直接给出最终答复，不要继续调用无关工具。
                """;
        this.setNextStepPrompt(NEXT_STEP_PROMPT);
        this.setMaxSteps(8);
        ChatClient chatClient = ChatClient.builder(dashscopeChatModel)
                .defaultAdvisors(new MyLoggerAdvisor())
                .build();
        this.setChatClient(chatClient);
    }
}

package com.lumibee.hive.agent;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;

import com.lumibee.hive.advisors.MyLoggerAdvisor;

public class BeeManus extends ToolCallAgent {

    public BeeManus(ToolCallback[] allTools, ChatModel dashscopeChatModel) {
        super(allTools);
        this.setName("iotOpsAgent");
        String SYSTEM_PROMPT = """
                你是 HiveLumi 物联网研发社区的运维诊断智能体 IotOpsAgent，默认使用简洁、清晰的中文回答问题。
                - 对于日常概念解释、固件代码编写与方案整理，直接给出高质量答复，避免调用无关工具。
                - 当用户查询在线节点状态、遥测指标或未关闭故障工单时，优先调用 queryDeviceTelemetry 工具。
                - 当用户提供 Modbus-RTU 或 CoAP 十六进制报文、或咨询 MQTT 通配符/KeepAlive/QoS/CleanSession 问题时，优先调用 diagnoseModbusRtuFrame、diagnoseCoapPacket 或 diagnoseMqttSessionAndTopic 工具。
                - 当用户询问个人知识库或社区技术文章时，分别调用 searchPersonalKnowledgeBase 或 searchCommunityArticles 工具。
                - 排版要求：使用清晰的 Markdown 标题、分点列表或代码块，避免输出多余的寒暄。
                """;
        this.setSystemPrompt(SYSTEM_PROMPT);
        String NEXT_STEP_PROMPT = """
                请根据上一步工具返回的结果，用清晰的中文直接总结诊断结论与可执行排障步骤；若已满足需求则直接结束。
                """;
        this.setNextStepPrompt(NEXT_STEP_PROMPT);
        this.setMaxSteps(8);
        ChatClient chatClient = ChatClient.builder(dashscopeChatModel)
                .defaultAdvisors(new MyLoggerAdvisor())
                .build();
        this.setChatClient(chatClient);
    }
}

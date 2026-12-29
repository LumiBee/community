package com.lumibee.hive.tools;

import com.lumibee.hive.iot.MqttTelemetryGatewayService;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.rag.HybridRagRetriever;
import com.lumibee.hive.service.ArticleRepository;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

@Configuration
public class ToolRegistration {

    @Value("${search-api.api-key:}")
    private String searchApiKey;

    @Value("${iot.agent.web-tools.enabled:false}")
    private boolean webToolsEnabled;

    @Bean
    public IotDeviceTelemetryTool iotDeviceTelemetryTool(ObjectProvider<MqttTelemetryGatewayService> gatewayProvider) {
        return new IotDeviceTelemetryTool(deviceId -> {
            MqttTelemetryGatewayService gateway = gatewayProvider.getIfAvailable();
            return gateway != null ? gateway.describeDeviceForAgent(deviceId) : "设备遥测服务未启动";
        });
    }

    @Bean
    public ToolCallback[] allTools(
            ObjectProvider<VectorStore> vectorStoreProvider,
            ObjectProvider<HybridRagRetriever> hybridRagRetrieverProvider,
            ObjectProvider<ArticleRepository> articleRepositoryProvider,
            ObjectProvider<ArticleMapper> articleMapperProvider,
            ObjectProvider<IotDeviceTelemetryTool> iotDeviceTelemetryToolProvider) {
        List<Object> tools = new ArrayList<>();
        tools.add(new TimeTool());
        tools.add(new KnowledgeBaseTool(vectorStoreProvider, hybridRagRetrieverProvider.getIfAvailable()));
        tools.add(new CommunityArticleSearchTool(articleRepositoryProvider, articleMapperProvider));
        tools.add(new IotProtocolDiagnosticTool());
        IotDeviceTelemetryTool telemetryTool = iotDeviceTelemetryToolProvider.getIfAvailable();
        if (telemetryTool != null) {
            tools.add(telemetryTool);
        }
        if (webToolsEnabled) {
            tools.add(new WebSearchTool(searchApiKey));
            tools.add(new WebScrapingTool());
        }
        tools.add(new TerminateTool());
        return ToolCallbacks.from(tools.toArray());
    }
}

package com.lumibee.hive.tools;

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

import java.net.http.HttpClient;

@Configuration
public class ToolRegistration {

    @Value("${search-api.api-key}")
    private String searchApiKey;
    @Value("${qweather.api.key}")
    private String qweatherApiKey;
    @Value("${qweather.api.weather-base-url}")
    private String qweatherApiBaseUrl;
    @Value("${qweather.api.geo-base-url}")
    private String geoApiBaseUrl;

    @Bean
    public ToolCallback[] allTools(
            ObjectProvider<VectorStore> vectorStoreProvider,
            ObjectProvider<HybridRagRetriever> hybridRagRetrieverProvider,
            ObjectProvider<ArticleRepository> articleRepositoryProvider,
            ObjectProvider<ArticleMapper> articleMapperProvider) {
        FileOperationTool fileOperationTool = new FileOperationTool();
        WebSearchTool webSearchTool = new WebSearchTool(searchApiKey);
        WebScrapingTool webScrapingTool = new WebScrapingTool();
        ResourceDownloadTool resourceDownloadTool = new ResourceDownloadTool();
        PDFGenerationTool pdfGenerationTool = new PDFGenerationTool();
        TimeTool timeTool = new TimeTool();
        WeatherQueryTool weatherQueryTool = new WeatherQueryTool(qweatherApiKey, qweatherApiBaseUrl, geoApiBaseUrl, HttpClient.newHttpClient());
        KnowledgeBaseTool knowledgeBaseTool = new KnowledgeBaseTool(
                vectorStoreProvider, hybridRagRetrieverProvider.getIfAvailable());
        CommunityArticleSearchTool communityArticleSearchTool = new CommunityArticleSearchTool(
                articleRepositoryProvider, articleMapperProvider);
        IotProtocolDiagnosticTool iotProtocolDiagnosticTool = new IotProtocolDiagnosticTool();
        TerminateTool terminateTool = new TerminateTool();
        // 注意：出于生产安全考虑，移除 TerminalOperationTool，防止 AI Agent 触发任意命令执行 (RCE)
        return ToolCallbacks.from(
            fileOperationTool,
            webSearchTool,
            webScrapingTool,
            resourceDownloadTool,
            pdfGenerationTool,
            timeTool,
            weatherQueryTool,
            knowledgeBaseTool,
            communityArticleSearchTool,
            iotProtocolDiagnosticTool,
            terminateTool
        );
    }
}

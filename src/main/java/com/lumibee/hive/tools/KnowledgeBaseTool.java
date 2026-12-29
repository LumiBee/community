package com.lumibee.hive.tools;

import com.lumibee.hive.dto.RagCitationDTO;
import com.lumibee.hive.rag.HybridRagRetriever;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

/**
 * 个人知识库检索工具：供 BeeManus Agent 在需要查阅用户私有文档、笔记或已同步文章时调用。
 */
public class KnowledgeBaseTool {

    private static final int MAX_PASSAGE_CHARS = 900;

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final HybridRagRetriever hybridRagRetriever;

    public KnowledgeBaseTool(
            ObjectProvider<VectorStore> vectorStoreProvider,
            HybridRagRetriever hybridRagRetriever) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.hybridRagRetriever = hybridRagRetriever;
    }

    public String searchPersonalKnowledgeBase(String query, String fileName) {
        return searchPersonalKnowledgeBase(query, fileName, Boolean.TRUE);
    }

    @Tool(description = "Search the user's personal RAG knowledge base (and optionally community published technical articles) using hybrid vector + BM25 + graph + rerank retrieval. Use this whenever the user asks about technical notes, uploaded files, or community engineering tutorials.")
    public String searchPersonalKnowledgeBase(
            @ToolParam(description = "Search question or technical keywords in Chinese or English") String query,
            @ToolParam(description = "Optional specific document filename to restrict search scope; pass empty string for full knowledge base search", required = false) String fileName,
            @ToolParam(description = "Whether to also include community published technical articles (defaults to true)", required = false) Boolean includeCommunity) {
        if (query == null || query.isBlank()) {
            return "检索关键词不能为空。";
        }
        Long userId = AgentUserContext.getCurrentUserId();
        if (userId == null) {
            return "当前未检测到已登录用户上下文，无法访问个人私有知识库。";
        }
        VectorStore vectorStore = vectorStoreProvider != null ? vectorStoreProvider.getIfAvailable() : null;
        if (vectorStore == null || hybridRagRetriever == null) {
            return "个人知识库检索服务（Elasticsearch）当前未启动或未配置。";
        }

        String scopedFile = (fileName != null && !fileName.isBlank()) ? fileName.trim() : null;
        boolean searchCommunity = includeCommunity == null || includeCommunity;
        try {
            HybridRagRetriever.RetrievalResult result = hybridRagRetriever.retrieve(
                    vectorStore, query.trim(), userId, scopedFile, "advanced", List.of(), 5, false, searchCommunity);
            List<Document> docs = result.getDocuments();
            if (docs == null || docs.isEmpty()) {
                return "个人知识库中未检索到与「" + query + "」高度相关的内容。";
            }

            List<RagCitationDTO> citations = result.getCitations();
            StringBuilder sb = new StringBuilder();
            sb.append("从个人知识库检索到 ").append(docs.size()).append(" 条相关片段（策略: ")
                    .append(result.getMode());
            if (result.getRouteType() != null) {
                sb.append(" / 路由: ").append(result.getRouteType());
            }
            sb.append("）：\n\n");

            for (int i = 0; i < docs.size(); i++) {
                RagCitationDTO citation = (citations != null && i < citations.size()) ? citations.get(i) : null;
                String source = citation != null ? citation.getSourceName() : "未知文档";
                String section = citation != null ? citation.getSectionTitle() : null;
                Integer page = citation != null ? citation.getPageNumber() : null;

                sb.append("[").append(i + 1).append("] 《").append(source).append("》");
                if (page != null) {
                    sb.append(" (第 ").append(page).append(" 页)");
                } else if (section != null && !section.isBlank()) {
                    sb.append(" (章节: ").append(section).append(")");
                }
                sb.append("\n");

                String text = docs.get(i).getText() != null ? docs.get(i).getText().trim() : "";
                if (text.length() > MAX_PASSAGE_CHARS) {
                    text = text.substring(0, MAX_PASSAGE_CHARS) + "...";
                }
                sb.append(text).append("\n\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "个人知识库检索异常: " + e.getMessage();
        }
    }
}

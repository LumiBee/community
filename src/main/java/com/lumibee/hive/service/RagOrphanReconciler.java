package com.lumibee.hive.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.KnowledgeDocumentMapper;
import com.lumibee.hive.mapper.RagEntityEdgeMapper;
import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.Article;
import com.lumibee.hive.model.KnowledgeDocument;
import com.lumibee.hive.model.RagEntityEdge;
import com.lumibee.hive.model.RagParentChunk;
import com.lumibee.hive.rag.RagRetrievalCacheService;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文章知识库孤儿数据夜间对账服务：扫描已删除或退回草稿的文章残留，清理 ES 向量切片、父块、图谱边与文档元数据。
 */
@Service
@Log4j2
public class RagOrphanReconciler {

    private static final Pattern ARTICLE_FILENAME_ID_PATTERN = Pattern.compile("^article:(\\d+)(?::|$)");

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final ArticleMapper articleMapper;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final RagParentChunkMapper parentChunkMapper;
    private final RagEntityEdgeMapper entityEdgeMapper;
    private final ObjectProvider<RagRetrievalCacheService> retrievalCacheServiceProvider;
    private final ObjectMapper objectMapper;

    @Value("${hive.rag.reconcile.enabled:true}")
    private boolean reconcileEnabled = true;

    @Autowired
    public RagOrphanReconciler(
            ObjectProvider<VectorStore> vectorStoreProvider,
            ArticleMapper articleMapper,
            KnowledgeDocumentMapper knowledgeDocumentMapper,
            @Autowired(required = false) RagParentChunkMapper parentChunkMapper,
            @Autowired(required = false) RagEntityEdgeMapper entityEdgeMapper,
            ObjectProvider<RagRetrievalCacheService> retrievalCacheServiceProvider,
            ObjectMapper objectMapper) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.articleMapper = articleMapper;
        this.knowledgeDocumentMapper = knowledgeDocumentMapper;
        this.parentChunkMapper = parentChunkMapper;
        this.entityEdgeMapper = entityEdgeMapper;
        this.retrievalCacheServiceProvider = retrievalCacheServiceProvider;
        this.objectMapper = objectMapper;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReconcileReport {
        private int scannedDocuments;
        private int removedDocuments;
        private int removedVectorChunks;
        private int removedParentChunks;
        private int removedGraphEdges;
        private long durationMs;
    }

    @Scheduled(cron = "${hive.rag.reconcile.cron:0 30 3 * * ?}")
    public void scheduledReconcile() {
        if (!reconcileEnabled) {
            return;
        }
        try {
            ReconcileReport report = reconcileOrphanedArticleKnowledge();
            if (report.getRemovedDocuments() > 0 || report.getRemovedParentChunks() > 0 || report.getRemovedGraphEdges() > 0) {
                log.info("夜间孤儿知识库对账完成: {}", report);
            }
        } catch (Exception e) {
            log.warn("夜间孤儿知识库对账失败: {}", e.getMessage());
        }
    }

    public ReconcileReport reconcileOrphanedArticleKnowledge() {
        long startMs = System.currentTimeMillis();
        Set<Integer> activeArticleIds = loadActiveArticleIds();
        List<KnowledgeDocument> articleDocs = knowledgeDocumentMapper.selectList(
                new LambdaQueryWrapper<KnowledgeDocument>().eq(KnowledgeDocument::getDocType, "article"));

        int removedDocuments = 0;
        int removedVectorChunks = 0;
        int removedParentChunks = 0;
        int removedGraphEdges = 0;
        Set<Long> touchedUsers = new HashSet<>();
        VectorStore vectorStore = vectorStoreProvider != null ? vectorStoreProvider.getIfAvailable() : null;

        if (articleDocs != null) {
            for (KnowledgeDocument doc : articleDocs) {
                Integer articleId = doc.getArticleId();
                if (articleId != null && activeArticleIds.contains(articleId)) {
                    continue;
                }
                List<String> chunkIds = parseChunkIds(doc.getChunkIds());
                if (!chunkIds.isEmpty() && vectorStore != null) {
                    try {
                        vectorStore.delete(chunkIds);
                        removedVectorChunks += chunkIds.size();
                    } catch (Exception e) {
                        log.warn("清理孤儿向量切片失败: docId={}, articleId={}, err={}",
                                doc.getId(), articleId, e.getMessage());
                    }
                }
                if (parentChunkMapper != null) {
                    LambdaQueryWrapper<RagParentChunk> pw = new LambdaQueryWrapper<RagParentChunk>()
                            .eq(RagParentChunk::getDocType, "article");
                    if (articleId != null) {
                        pw.eq(RagParentChunk::getArticleId, articleId);
                    } else if (doc.getUserId() != null && doc.getSourceName() != null) {
                        pw.eq(RagParentChunk::getUserId, doc.getUserId())
                                .eq(RagParentChunk::getSourceFilename, doc.getSourceName());
                    } else {
                        pw = null;
                    }
                    if (pw != null) {
                        removedParentChunks += parentChunkMapper.delete(pw);
                    }
                }
                if (entityEdgeMapper != null && doc.getSourceName() != null && !doc.getSourceName().isBlank()) {
                    removedGraphEdges += entityEdgeMapper.delete(new LambdaQueryWrapper<RagEntityEdge>()
                            .eq(RagEntityEdge::getDocType, "article")
                            .eq(RagEntityEdge::getSourceFilename, doc.getSourceName()));
                }
                knowledgeDocumentMapper.deleteById(doc.getId());
                removedDocuments++;
                if (doc.getUserId() != null) {
                    touchedUsers.add(doc.getUserId());
                }
            }
        }

        if (parentChunkMapper != null) {
            List<RagParentChunk> articleParents = parentChunkMapper.selectList(
                    new LambdaQueryWrapper<RagParentChunk>().eq(RagParentChunk::getDocType, "article"));
            if (articleParents != null) {
                for (RagParentChunk parent : articleParents) {
                    Integer id = parent.getArticleId() != null
                            ? parent.getArticleId()
                            : parseArticleIdFromFilename(parent.getSourceFilename());
                    if (id == null || !activeArticleIds.contains(id)) {
                        removedParentChunks += parentChunkMapper.deleteById(parent.getId());
                        if (parent.getUserId() != null) {
                            touchedUsers.add(parent.getUserId());
                        }
                    }
                }
            }
        }

        if (entityEdgeMapper != null) {
            List<RagEntityEdge> articleEdges = entityEdgeMapper.selectList(
                    new LambdaQueryWrapper<RagEntityEdge>().eq(RagEntityEdge::getDocType, "article"));
            if (articleEdges != null) {
                for (RagEntityEdge edge : articleEdges) {
                    Integer id = parseArticleIdFromFilename(edge.getSourceFilename());
                    if (id != null && !activeArticleIds.contains(id)) {
                        removedGraphEdges += entityEdgeMapper.deleteById(edge.getId());
                        if (edge.getUserId() != null) {
                            touchedUsers.add(edge.getUserId());
                        }
                    }
                }
            }
        }

        if (removedDocuments > 0 || removedParentChunks > 0 || removedGraphEdges > 0) {
            RagRetrievalCacheService cacheService = retrievalCacheServiceProvider != null
                    ? retrievalCacheServiceProvider.getIfAvailable()
                    : null;
            if (cacheService != null) {
                for (Long userId : touchedUsers) {
                    cacheService.invalidateUserCache(userId);
                }
                cacheService.invalidateCommunityCache();
            }
        }

        return ReconcileReport.builder()
                .scannedDocuments(articleDocs != null ? articleDocs.size() : 0)
                .removedDocuments(removedDocuments)
                .removedVectorChunks(removedVectorChunks)
                .removedParentChunks(removedParentChunks)
                .removedGraphEdges(removedGraphEdges)
                .durationMs(System.currentTimeMillis() - startMs)
                .build();
    }

    private Set<Integer> loadActiveArticleIds() {
        List<Article> active = articleMapper.selectList(new LambdaQueryWrapper<Article>()
                .select(Article::getArticleId)
                .eq(Article::getStatus, Article.ArticleStatus.published)
                .eq(Article::getDeleted, 0));
        Set<Integer> ids = new HashSet<>();
        if (active != null) {
            for (Article a : active) {
                if (a != null && a.getArticleId() != null) {
                    ids.add(a.getArticleId());
                }
            }
        }
        return ids;
    }

    private List<String> parseChunkIds(String chunkIdsJson) {
        if (chunkIdsJson == null || chunkIdsJson.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = objectMapper.readValue(chunkIdsJson, new TypeReference<>() {});
            return parsed != null ? parsed : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private Integer parseArticleIdFromFilename(String sourceFilename) {
        if (sourceFilename == null || sourceFilename.isBlank()) {
            return null;
        }
        Matcher matcher = ARTICLE_FILENAME_ID_PATTERN.matcher(sourceFilename);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}

package com.lumibee.hive.rag;

import com.lumibee.hive.mapper.RagEntityEdgeMapper;
import com.lumibee.hive.mapper.RagParentChunkMapper;
import com.lumibee.hive.model.RagEntityEdge;
import com.lumibee.hive.model.RagParentChunk;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeGraphServiceTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    void extractsEntitiesInfersCausalAndSolutionRelationsAndIndexesGraph() {
        RagEntityEdgeMapper edgeMapper = mock(RagEntityEdgeMapper.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);
        KnowledgeGraphService service = new KnowledgeGraphService(providerOf(edgeMapper), providerOf(parentMapper));

        List<String> entities = service.extractEntities(
                "在 Spring Boot 中通过 @DistributedLock 配合 Redisson 解决 Redis 分布式锁并发问题。");
        assertTrue(entities.contains("spring boot"));
        assertTrue(entities.contains("@distributedlock"));
        assertTrue(entities.contains("redisson"));
        assertTrue(entities.contains("redis"));
        assertTrue(entities.contains("分布式锁"));

        assertEquals("SOLVES", service.inferRelation("通过互斥锁解决缓存击穿问题"));
        assertEquals("CAUSES", service.inferRelation("RestartClassLoader 导致 ClassCastException 异常"));

        service.indexDocumentGraph(1L, "分布式锁指南.md", List.of(
                new MarkdownSectionSplitter.ParentChunk(
                        "1:article:p0", "分布式锁", null, 0,
                        "通过 Redisson 分布式锁解决 Redis 并发写冲突。")));

        verify(edgeMapper, atLeastOnce()).insert(any(RagEntityEdge.class));
    }

    @Test
    void expandsTwoHopContextAcrossRelatedDocuments() {
        RagEntityEdgeMapper edgeMapper = mock(RagEntityEdgeMapper.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);

        RagEntityEdge hop1Edge = new RagEntityEdge();
        hop1Edge.setSourceEntity("redisson");
        hop1Edge.setTargetEntity("分布式锁");
        hop1Edge.setRelation("SOLVES");
        hop1Edge.setParentKey("p-lock");
        hop1Edge.setSourceFilename("分布式锁使用指南.md");
        hop1Edge.setWeight(1.35);

        RagEntityEdge hop2Edge = new RagEntityEdge();
        hop2Edge.setSourceEntity("分布式锁");
        hop2Edge.setTargetEntity("缓存击穿");
        hop2Edge.setRelation("SOLVES");
        hop2Edge.setParentKey("p-cache");
        hop2Edge.setSourceFilename("自动清理缓存设计.md");
        hop2Edge.setWeight(1.35);

        when(edgeMapper.selectList(any())).thenReturn(List.of(hop1Edge), List.of(hop2Edge));

        RagParentChunk c1 = new RagParentChunk();
        c1.setParentKey("p-lock");
        c1.setUserId(1L);
        c1.setDocType("article");
        c1.setSourceFilename("分布式锁使用指南.md");
        c1.setContent("Redisson 看门狗机制保障分布式锁稳定性。");

        RagParentChunk c2 = new RagParentChunk();
        c2.setParentKey("p-cache");
        c2.setUserId(1L);
        c2.setDocType("article");
        c2.setSourceFilename("自动清理缓存设计.md");
        c2.setContent("配合互斥锁与分级 TTL 防护缓存击穿。");

        when(parentMapper.selectList(any())).thenReturn(List.of(c1, c2));

        KnowledgeGraphService service = new KnowledgeGraphService(providerOf(edgeMapper), providerOf(parentMapper));
        List<Document> docs = service.expandMultiHopContext(1L, "Redisson 如何配合缓存防护？", null, 5);

        assertEquals(2, docs.size());
        assertEquals(Boolean.TRUE, docs.get(0).getMetadata().get("graph_hop"));

        when(edgeMapper.selectList(any())).thenReturn(List.of(hop1Edge, hop2Edge));
        Map<String, Object> summary = service.getUserGraphSummary(1L, 20);
        assertFalse(((List<?>) summary.get("nodes")).isEmpty());
        assertEquals(2, summary.get("edgeCount"));
    }
}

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

        verify(edgeMapper, atLeastOnce()).insertBatch(any());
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

        when(edgeMapper.selectByEntitiesIndexed(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(List.of(hop1Edge), List.of(hop2Edge));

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

    @Test
    void extractsIotEntitiesAndAvoidsCrossSentenceSpuriousCausalEdges() {
        RagEntityEdgeMapper edgeMapper = mock(RagEntityEdgeMapper.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);
        KnowledgeGraphService service = new KnowledgeGraphService(providerOf(edgeMapper), providerOf(parentMapper));

        List<RagEntityEdge> inserted = new java.util.ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> {
            List<RagEntityEdge> batch = inv.getArgument(0);
            inserted.addAll(batch);
            return batch.size();
        }).when(edgeMapper).insertBatch(any());

        service.indexDocumentGraph(2L, "iot_mqtt.md", List.of(
                new MarkdownSectionSplitter.ParentChunk(
                        "2:md:p0", "物联网网关", null, 0,
                        "ESP32 通过 MQTT 协议连接边缘网关。Redis 异常导致缓存击穿。")));

        List<String> iotEntities = service.extractEntities("ESP32 通过 MQTT 与 LoRa 实现低功耗边缘计算数据采集。");
        assertTrue(iotEntities.contains("esp32"));
        assertTrue(iotEntities.contains("mqtt"));
        assertTrue(iotEntities.contains("lora"));
        assertTrue(iotEntities.contains("边缘计算"));
        assertTrue(iotEntities.contains("数据采集"));

        assertFalse(inserted.isEmpty());
        assertTrue(inserted.stream().noneMatch(e ->
                ("esp32".equals(e.getSourceEntity()) || "mqtt".equals(e.getSourceEntity()))
                        && "缓存击穿".equals(e.getTargetEntity())
                        && "CAUSES".equals(e.getRelation())));
        assertTrue(inserted.stream().anyMatch(e ->
                "redis".equals(e.getSourceEntity())
                        && "缓存击穿".equals(e.getTargetEntity())
                        && "CAUSES".equals(e.getRelation())));
    }

    @Test
    void extractsOpenHeuristicEntitiesAndAppliesEntityIdfDecay() {
        RagEntityEdgeMapper edgeMapper = mock(RagEntityEdgeMapper.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);
        KnowledgeGraphService service = new KnowledgeGraphService(providerOf(edgeMapper), providerOf(parentMapper));

        List<String> openEntities = service.extractEntities(
                "使用 `ThreadLocalRandom` 与 TLS-PSK 配合令牌桶算法，预防 RS-485 网关并发限流异常。");
        assertTrue(openEntities.contains("threadlocalrandom"));
        assertTrue(openEntities.contains("tls-psk"));
        assertTrue(openEntities.contains("rs-485"));
        assertTrue(openEntities.contains("令牌桶算法"));

        RagEntityEdge commonEdge = new RagEntityEdge();
        commonEdge.setSourceEntity("redis");
        commonEdge.setTargetEntity("分布式锁");
        commonEdge.setRelation("CO_OCCURS");
        commonEdge.setParentKey("p-common");
        commonEdge.setSourceFilename("八股.md");
        commonEdge.setWeight(1.0);

        RagEntityEdge commonOtherDoc = new RagEntityEdge();
        commonOtherDoc.setSourceEntity("redis");
        commonOtherDoc.setTargetEntity("持久机制");
        commonOtherDoc.setRelation("CO_OCCURS");
        commonOtherDoc.setParentKey("p-other");
        commonOtherDoc.setSourceFilename("Redis07.md");
        commonOtherDoc.setWeight(1.0);

        RagEntityEdge rareEdge = new RagEntityEdge();
        rareEdge.setSourceEntity("redisson");
        rareEdge.setTargetEntity("分布式锁");
        rareEdge.setRelation("SOLVES");
        rareEdge.setParentKey("p-rare");
        rareEdge.setSourceFilename("分布式锁使用指南.md");
        rareEdge.setWeight(1.0);

        when(edgeMapper.selectByEntitiesIndexed(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(List.of(commonEdge, commonOtherDoc, rareEdge), List.of());

        RagParentChunk commonChunk = new RagParentChunk();
        commonChunk.setParentKey("p-common");
        commonChunk.setUserId(1L);
        commonChunk.setDocType("markdown");
        commonChunk.setSourceFilename("八股.md");
        commonChunk.setContent("泛化面试综述。");

        RagParentChunk rareChunk = new RagParentChunk();
        rareChunk.setParentKey("p-rare");
        rareChunk.setUserId(1L);
        rareChunk.setDocType("markdown");
        rareChunk.setSourceFilename("分布式锁使用指南.md");
        rareChunk.setContent("Redisson 看门狗机制。");

        when(parentMapper.selectList(any())).thenReturn(List.of(commonChunk, rareChunk));

        List<Document> docs = service.expandMultiHopContext(
                1L, "Redis 和 Redisson 如何协同分布式锁？", null, 5, true);
        assertEquals(2, docs.size());
        assertEquals("p-rare", docs.get(0).getId());
    }

    @Test
    void bipartitePprScoresConvergeAndNormalizesIotAliases() {
        RagEntityEdgeMapper edgeMapper = mock(RagEntityEdgeMapper.class);
        RagParentChunkMapper parentMapper = mock(RagParentChunkMapper.class);
        KnowledgeGraphService service = new KnowledgeGraphService(providerOf(edgeMapper), providerOf(parentMapper));

        assertEquals("modbus-rtu", service.normalizeEntity("Modbus RTU"));
        assertEquals("rs-485", service.normalizeEntity("RS485"));
        assertEquals("crc-16", service.normalizeEntity("CRC16"));
        assertEquals("sht3x", service.normalizeEntity("SHT31"));

        RagEntityEdge e1 = new RagEntityEdge();
        e1.setSourceEntity("modbus-rtu");
        e1.setTargetEntity("crc-16");
        e1.setRelation("IMPLEMENTS");
        e1.setParentKey("p-frame");
        e1.setWeight(1.35);

        RagEntityEdge e2 = new RagEntityEdge();
        e2.setSourceEntity("crc-16");
        e2.setTargetEntity("rs-485");
        e2.setRelation("CAUSES");
        e2.setParentKey("p-phy");
        e2.setWeight(1.35);

        Map<String, Double> scores = service.runBipartitePpr(
                List.of("modbus-rtu"),
                List.of(e1, e2),
                Map.of("modbus-rtu", 1.2, "crc-16", 1.0, "rs-485", 0.9));

        assertTrue(scores.containsKey("p-frame"));
        assertTrue(scores.containsKey("p-phy"));
        assertTrue(scores.get("p-frame") > scores.get("p-phy"));
    }
}

package com.lumibee.hive.rag;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarkdownSectionSplitterTest {

    @Test
    void splitsByHeadingBreadcrumbAndStripsFrontmatter() {
        String md = """
                ---
                title: Redis 笔记
                tags: [Redis]
                ---

                # Redis 架构

                总览说明。

                ## 哨兵模式

                哨兵监控主节点健康状态并在故障时触发自动切换。

                ### 客观下线

                当超过 quorum 数量的哨兵确认主观下线后进入客观下线状态。
                """;

        MarkdownSectionSplitter splitter = new MarkdownSectionSplitter();
        List<Document> chunks = splitter.split("Redis10_哨兵模式.md", md, Map.of("doc_type", "markdown"));

        assertEquals(3, chunks.size());
        assertFalse(chunks.get(0).getText().contains("tags: [Redis]"));
        assertTrue(String.valueOf(chunks.get(2).getMetadata().get("section_title")).contains("哨兵模式 > 客观下线"));
        assertEquals(0, chunks.get(0).getMetadata().get("chunk_index"));
        assertEquals(3, chunks.get(0).getMetadata().get("total_chunks"));
    }

    @Test
    void preservesCodeFenceAcrossParagraphs() {
        String md = """
                ## 分布式锁示例

                下面是一段包含空行的 Java 代码块：

                ```java
                RLock lock = redissonClient.getLock("order:1");

                lock.lock();
                try {
                    processOrder();
                } finally {
                    lock.unlock();
                }
                ```
                """;

        MarkdownSectionSplitter splitter = new MarkdownSectionSplitter();
        List<Document> chunks = splitter.split("分布式锁使用指南.md", md, Map.of(), 600, 80);

        assertEquals(1, chunks.size());
        String text = chunks.get(0).getText();
        assertTrue(text.contains("```java"));
        assertTrue(text.contains("lock.unlock();"));
        assertTrue(text.contains("```"));
    }

    @Test
    void splitsParentChildWithLinkedParentKeysAndPageNumbers() {
        String longSection = """
                # 分布式架构深度解析

                ## 缓存一致性方案

                第一段详细探讨缓存双写一致性的延时双删策略，分析并发写请求在主从复制延迟场景下可能引发的脏读问题，并给出基于 Binlog 订阅的异步补偿流程。

                第二段继续深入介绍分布式锁与版本号控制机制，通过单调递增版本戳防止旧消息覆盖新状态，确保最终一致性窗口可控。

                第三段补充监控告警与降级预案，包含缓存击穿互斥锁与逻辑过期字段的配合使用细节。
                """;

        MarkdownSectionSplitter splitter = new MarkdownSectionSplitter();
        MarkdownSectionSplitter.ParentChildResult result = splitter.splitParentChild(
                "cache.md", longSection, Map.of("doc_type", "markdown"), "u1:md", 1200, 100, 140, 30);

        assertEquals(2, result.parents().size());
        assertTrue(result.childDocuments().size() > result.parents().size());
        var parentKeys = result.parents().stream()
                .map(MarkdownSectionSplitter.ParentChunk::parentKey)
                .collect(java.util.stream.Collectors.toSet());
        assertTrue(result.childDocuments().stream()
                .allMatch(doc -> parentKeys.contains(doc.getMetadata().get("parent_key"))));

        MarkdownSectionSplitter.ParentChildResult pdfResult = splitter.splitPagesParentChild(
                "guide.pdf",
                List.of(
                        new MarkdownSectionSplitter.PageSectionInput(1, "第一页正文内容，介绍基础架构。"),
                        new MarkdownSectionSplitter.PageSectionInput(2, "第二页正文内容，介绍高可用方案。")),
                Map.of("doc_type", "pdf"),
                "u1:pdf");
        assertEquals(2, pdfResult.parents().size());
        assertEquals(1, pdfResult.parents().get(0).pageNumber());
        assertEquals(2, pdfResult.childDocuments().get(1).getMetadata().get("page_number"));
    }

    @Test
    void splitsIotMarkdownTableWithDualRepresentationAndCarriesHeadingsAcrossPages() {
        String md = """
                ## Modbus 异常码

                | 异常码 | 名称 | 说明 |
                | --- | --- | --- |
                | 0x01 | 非法功能码 | 设备不支持请求的功能码 |
                | 0x02 | 非法数据地址 | 寄存器地址超出允许范围 |
                """;
        MarkdownSectionSplitter splitter = new MarkdownSectionSplitter();
        MarkdownSectionSplitter.ParentChildResult res = splitter.splitParentChild(
                "modbus.md", md, Map.of("doc_type", "markdown"), "u1:iot");

        assertEquals(1, res.parents().size());
        assertTrue(res.parents().get(0).content().contains("| 异常码 | 名称 | 说明 |"));
        Document kvChild = res.childDocuments().stream()
                .filter(d -> "table_kv".equals(d.getMetadata().get("chunk_type")))
                .findFirst()
                .orElseThrow();
        assertTrue(kvChild.getText().contains("[错误码表]"));
        assertTrue(kvChild.getText().contains("异常码=0x02"));

        MarkdownSectionSplitter.ParentChildResult paged = splitter.splitPagesParentChild(
                "manual.pdf",
                List.of(
                        new MarkdownSectionSplitter.PageSectionInput(1, "# 第一章 协议栈\n\n## 帧格式\n\n帧头与地址定义。"),
                        new MarkdownSectionSplitter.PageSectionInput(2, "CRC16 校验码紧跟在数据域之后。")),
                Map.of("doc_type", "pdf"),
                "u1:pdf");
        assertTrue(paged.parents().get(1).sectionTitle().contains("第一章 协议栈 > 帧格式"));
    }

    @Test
    void hardWindowSplitCoversEntireTextWithoutDroppingCharacters() {
        MarkdownSectionSplitter splitter = new MarkdownSectionSplitter();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sb.append("SENTENCE_").append(i).append("物联网边缘节点遥测数据校验。");
        }
        String text = sb.toString();
        List<String> pieces = splitter.hardWindowSplit(text, 160, 40);
        assertTrue(pieces.size() > 3);
        for (int i = 0; i < 40; i++) {
            String marker = "SENTENCE_" + i;
            assertTrue(pieces.stream().anyMatch(p -> p.contains(marker)), "Missing marker: " + marker);
        }
    }
}

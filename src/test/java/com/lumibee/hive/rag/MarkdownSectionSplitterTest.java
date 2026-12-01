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
}

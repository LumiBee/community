package com.lumibee.hive.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class QueryRouterTest {

    private final QueryRouter router = new QueryRouter();

    @Test
    void routesCodeIdentifiersAndErrorCodesToExactTerm() {
        assertEquals(QueryRouter.RouteType.EXACT_TERM,
                router.route("RestartClassLoader 导致的 ClassCastException 异常", null, List.of()));
        assertEquals(QueryRouter.RouteType.EXACT_TERM,
                router.route("@DistributedLock Redisson 参数", null, List.of()));
    }

    @Test
    void routesDocumentOverviewQueriesToGlobalSummary() {
        assertEquals(QueryRouter.RouteType.GLOBAL_SUMMARY,
                router.route("请总结这篇文档的核心内容", "Redis.pdf", List.of()));
        assertEquals(QueryRouter.RouteType.GLOBAL_SUMMARY,
                router.route("帮我梳理一下这篇文章的大纲和核心观点", null, List.of()));
    }

    @Test
    void routesMultiTurnAndTroubleshootingToSemanticComplex() {
        assertEquals(QueryRouter.RouteType.SEMANTIC_COMPLEX,
                router.route("它的过期时间怎么设置？", "Redis.pdf", List.of("用户: 分布式锁怎么实现")));
        assertEquals(QueryRouter.RouteType.SEMANTIC_COMPLEX,
                router.route("为什么创建收藏夹后前端页面不马上显示？", null, List.of()));
    }
}

package com.lumibee.hive.tools;

/**
 * 线程级 Agent 用户上下文载体：
 * 在虚拟线程执行 Agent 工具调用期间传递当前已认证用户 ID，防止模型参数伪造跨用户访问。
 */
public final class AgentUserContext {

    private static final ThreadLocal<Long> CURRENT_USER_ID = new ThreadLocal<>();

    private AgentUserContext() {
    }

    public static void setCurrentUserId(Long userId) {
        if (userId == null) {
            CURRENT_USER_ID.remove();
        } else {
            CURRENT_USER_ID.set(userId);
        }
    }

    public static Long getCurrentUserId() {
        return CURRENT_USER_ID.get();
    }

    public static void clear() {
        CURRENT_USER_ID.remove();
    }
}

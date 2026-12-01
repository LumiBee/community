package com.lumibee.hive.agent;

import lombok.Data;
import lombok.EqualsAndHashCode;

@EqualsAndHashCode(callSuper = true)
@Data
public abstract class ReActAgent extends BaseAgent {

    /**
     * 代理的思考方法
     * 子类需要实现具体的思考逻辑
     *
     * @return 是否继续执行工具行动：true 表示需要执行 act()，false 表示已完成思考直接输出最终回复
     */
    public abstract boolean think();

    /**
     * 代理的行动方法
     * 子类需要实现具体的行动逻辑
     *
     * @return 行动结果
     */
    public abstract String act();

    /**
     * 当无需调用工具时返回模型的最终文本答复。
     */
    protected String getLastAssistantText() {
        return "";
    }

    @Override
    public String step() {
        try {
            boolean shouldAct = think();
            if (!shouldAct) {
                setState(AgentState.FINISHED);
                String finalText = getLastAssistantText();
                return (finalText != null && !finalText.isBlank()) ? finalText : "已完成回复。";
            }
            return act();
        } catch (Exception e) {
            setState(AgentState.ERROR);
            return "步骤执行失败: " + e.getMessage();
        }
    }
}

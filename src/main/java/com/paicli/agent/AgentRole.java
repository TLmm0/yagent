package com.paicli.agent;

/**
 * Agent 角色定义 - Multi-Agent 系统中的角色分工
 */
public enum AgentRole {
    EXPLORER("探索者", "只读地在代码库里查清一件事，中间过程留在自己的上下文里，只把结论摘要交回主 Agent");

    private final String displayName;
    private final String description;

    AgentRole(String displayName, String description) {
        this.displayName = displayName;
        this.description = description;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getDescription() {
        return description;
    }
}

package com.paicli.prompt;

public enum PromptMode {
    AGENT("modes/agent.md"),
    /** /plan 规划阶段的说明。不拼进 system prompt，由 PlanModeRunner 随用户消息注入，免得打掉提示词缓存。 */
    PLAN("modes/plan.md"),
    SUBAGENT_EXPLORER("modes/subagent-explorer.md");

    private final String resourcePath;

    PromptMode(String resourcePath) {
        this.resourcePath = resourcePath;
    }

    public String resourcePath() {
        return resourcePath;
    }
}

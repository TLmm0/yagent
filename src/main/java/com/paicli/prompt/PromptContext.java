package com.paicli.prompt;

import java.util.LinkedHashMap;
import java.util.Map;

public record PromptContext(
        String approvalMode,
        String projectMemoryContext,
        String memoryContext,
        String externalContext,
        String skillIndex,
        boolean toolsEnabled,
        Map<String, String> variables,
        String environmentContext,
        String hookContext
) {
    public static Builder builder() {
        return new Builder();
    }

    public static PromptContext empty() {
        return builder().build();
    }

    public String variable(String key) {
        if (variables == null || key == null) {
            return "";
        }
        return variables.getOrDefault(key, "");
    }

    public static final class Builder {
        private String approvalMode = "suggest";
        private String projectMemoryContext = "";
        private String memoryContext = "";
        private String externalContext = "";
        private String skillIndex = "";
        private boolean toolsEnabled = true;
        private final Map<String, String> variables = new LinkedHashMap<>();
        private String environmentContext = "";
        private String hookContext = "";

        public Builder approvalMode(String approvalMode) {
            if (approvalMode != null && !approvalMode.isBlank()) {
                this.approvalMode = approvalMode.trim();
            }
            return this;
        }

        public Builder projectMemoryContext(String projectMemoryContext) {
            this.projectMemoryContext = normalize(projectMemoryContext);
            return this;
        }

        public Builder memoryContext(String memoryContext) {
            this.memoryContext = normalize(memoryContext);
            return this;
        }

        public Builder externalContext(String externalContext) {
            this.externalContext = normalize(externalContext);
            return this;
        }

        public Builder skillIndex(String skillIndex) {
            this.skillIndex = normalize(skillIndex);
            return this;
        }

        /** 拼在 Runtime Context 日期之后的环境信息（操作系统、项目根、git、模型），见 {@link EnvironmentInfo}。 */
        public Builder environmentContext(String environmentContext) {
            this.environmentContext = normalize(environmentContext);
            return this;
        }

        /** SessionStart hook 给的上下文，一段对话内不变，见 {@code Agent.sessionHookContext}。 */
        public Builder hookContext(String hookContext) {
            this.hookContext = normalize(hookContext);
            return this;
        }

        public Builder toolsEnabled(boolean toolsEnabled) {
            this.toolsEnabled = toolsEnabled;
            return this;
        }

        public Builder variable(String key, Object value) {
            if (key != null && !key.isBlank() && value != null) {
                this.variables.put(key.trim(), String.valueOf(value));
            }
            return this;
        }

        public PromptContext build() {
            return new PromptContext(approvalMode, projectMemoryContext, memoryContext, externalContext,
                    skillIndex, toolsEnabled, Map.copyOf(variables), environmentContext, hookContext);
        }

        private static String normalize(String value) {
            return value == null ? "" : value.trim();
        }
    }
}

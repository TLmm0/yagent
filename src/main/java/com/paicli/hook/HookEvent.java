package com.paicli.hook;

import java.util.Arrays;
import java.util.Optional;

/**
 * yagent 支持的 hook 事件。配置里的名字和 Claude Code 一致，现成的 hooks.json 和脚本可以直接搬过来用。
 */
public enum HookEvent {
    /** 一段对话的第一条输入之前：进程启动后、/clear 后、/resume 后。输出进 system prompt。 */
    SESSION_START("SessionStart", false),
    /** 用户输入进历史之前。可以拦下这条输入，也可以补充上下文。 */
    USER_PROMPT_SUBMIT("UserPromptSubmit", true),
    /** 工具执行之前（在审批之前）。可以拦下这次调用。 */
    PRE_TOOL_USE("PreToolUse", true),
    /** 工具成功执行之后。可以把反馈交给模型。 */
    POST_TOOL_USE("PostToolUse", true),
    /** 主 Agent 准备收尾时。可以要求它继续。 */
    STOP("Stop", true),
    /** 子 Agent 准备收尾时。可以要求它继续。 */
    SUBAGENT_STOP("SubagentStop", true);

    private final String configName;
    private final boolean canBlock;

    HookEvent(String configName, boolean canBlock) {
        this.configName = configName;
        this.canBlock = canBlock;
    }

    /** hooks.json 里用的事件名，也是 stdin 里的 {@code hook_event_name}。 */
    public String configName() {
        return configName;
    }

    /** 退出码 2 或 {@code decision:"block"} 对这个事件是否有效。SessionStart 只能注入上下文，拦不住什么。 */
    public boolean canBlock() {
        return canBlock;
    }

    /** 是否按 matcher 过滤：工具前后匹配工具名，SessionStart 匹配来源；其余事件忽略 matcher。 */
    public boolean usesMatcher() {
        return this == SESSION_START || this == PRE_TOOL_USE || this == POST_TOOL_USE;
    }

    /** 纯文本 stdout 是否当作上下文注入。和 Claude Code 一样，只有这两个事件这样处理。 */
    public boolean plainStdoutIsContext() {
        return this == SESSION_START || this == USER_PROMPT_SUBMIT;
    }

    public static Optional<HookEvent> fromConfigName(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return Arrays.stream(values())
                .filter(event -> event.configName.equals(name.trim()))
                .findFirst();
    }
}

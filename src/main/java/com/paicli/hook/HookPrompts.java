package com.paicli.hook;

import com.paicli.prompt.PromptRepository;

import java.util.Map;

/**
 * hook 输出交给模型时外面套的说明，模板在 {@code prompts/hooks/}。
 *
 * <p>都写明「来自用户配置的 hook」：模型要分得清这是用户自己的脚本说的，不是工具输出，也不是外部网页里的话。
 * 工具前后的说明拼在 {@code <untrusted_content>} 包裹之外，否则会被当成外部内容忽略。</p>
 */
public final class HookPrompts {

    private HookPrompts() {
    }

    /** SessionStart 的输出，进 system prompt 的「Hook Context」段。 */
    public static String sessionContext(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        return PromptRepository.renderBuiltinRequired("hooks/session-context.md",
                Map.of("content", content.strip())).strip();
    }

    /** UserPromptSubmit 的输出，作为一条 user 消息放在用户输入前面。 */
    public static String promptContext(String content) {
        return PromptRepository.renderBuiltinRequired("hooks/prompt-context.md",
                Map.of("content", content == null ? "" : content.strip())).strip();
    }

    /** PreToolUse / PostToolUse 的输出，拼在这次工具结果后面。 */
    public static String toolNote(HookEvent event, String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        return PromptRepository.renderBuiltinRequired("hooks/tool-note.md",
                Map.of("event", event.configName(), "content", content.strip())).strip();
    }

    /** Stop / SubagentStop 要求继续时追加的那条 user 消息。 */
    public static String stopContinue(String reason) {
        return PromptRepository.renderBuiltinRequired("hooks/stop-continue.md",
                Map.of("reason", reason == null || reason.isBlank() ? "hook 没有给出原因" : reason.strip())).strip();
    }
}

package com.paicli.hook;

import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * hooks.json 里的一条命令 hook。matcher 在加载时就编译好：写错的正则在启动提示里报出来，
 * 而不是等到第一次调工具时才发现它从没生效过。
 *
 * @param event          事件
 * @param matcher        原样保留的 matcher，空串表示匹配全部
 * @param command        交给 {@code bash -c} 执行的命令
 * @param timeoutSeconds 超时秒数，超时后强制结束进程
 * @param scope          来自用户级还是项目级配置
 * @param source         配置文件路径，/hooks 里展示
 */
public record HookDefinition(HookEvent event,
                             String matcher,
                             String command,
                             int timeoutSeconds,
                             Scope scope,
                             Path source,
                             Pattern compiledMatcher) {

    public enum Scope {
        USER("用户级"),
        PROJECT("项目级");

        private final String label;

        Scope(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public HookDefinition {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(scope, "scope");
        matcher = matcher == null ? "" : matcher.trim();
    }

    /**
     * 按 Claude Code 的约定匹配：matcher 为空或 {@code *} 时匹配全部，否则按正则整串匹配，
     * 所以 {@code write_file} 只匹配 write_file，{@code write_file|edit_file} 匹配两者。
     * 不用 matcher 的事件（UserPromptSubmit、Stop……）一律匹配。
     */
    public boolean matches(String target) {
        if (!event.usesMatcher() || matchesEverything()) {
            return true;
        }
        return compiledMatcher != null && target != null && compiledMatcher.matcher(target).matches();
    }

    public boolean matchesEverything() {
        return matcher.isEmpty() || "*".equals(matcher);
    }
}

package com.paicli.hook;

import java.util.List;

/**
 * 启动时读到的 hook 配置快照。运行中不重读：中途改 hooks.json 要重启才生效，
 * 这样模型或别的进程在会话中途改了文件，也不会立刻多出一段会自动执行的命令。
 *
 * @param definitions 按「用户级在前、项目级在后、文件内原顺序」排好的 hook
 * @param warnings    加载时跳过的条目和原因，启动提示和 /hooks 里展示
 */
public record HookConfig(List<HookDefinition> definitions, List<String> warnings) {

    private static final HookConfig EMPTY = new HookConfig(List.of(), List.of());

    public HookConfig {
        definitions = definitions == null ? List.of() : List.copyOf(definitions);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public static HookConfig empty() {
        return EMPTY;
    }

    public List<HookDefinition> forEvent(HookEvent event) {
        return definitions.stream().filter(definition -> definition.event() == event).toList();
    }

    public boolean isEmpty() {
        return definitions.isEmpty();
    }

    public long count(HookDefinition.Scope scope) {
        return definitions.stream().filter(definition -> definition.scope() == scope).count();
    }
}

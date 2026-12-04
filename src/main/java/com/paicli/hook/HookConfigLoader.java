package com.paicli.hook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 读取并合并 {@code ~/.paicli/hooks.json}（用户级）和 {@code <项目>/.paicli/hooks.json}（项目级）。
 *
 * <p>格式和 Claude Code settings 里的 {@code hooks} 段一样：</p>
 * <pre>
 * { "hooks": { "PreToolUse": [ { "matcher": "execute_command",
 *                                "hooks": [ { "type": "command", "command": "...", "timeout": 30 } ] } ] } }
 * </pre>
 * <p>没有外层 {@code hooks} 时把整个对象当作事件表，方便只写这一段的人。</p>
 *
 * <p>从不抛异常：文件读不了、JSON 写错、事件名不认识、类型不支持，都变成一条警告并跳过那一部分。
 * 一个项目的 hook 写错了不该让 yagent 启动不了，但也不能悄悄当它不存在。
 * 不做 {@code ${VAR}} 展开：命令交给 bash 执行，环境变量由 bash 自己展开。</p>
 */
public final class HookConfigLoader {

    public static final String FILE_NAME = "hooks.json";
    public static final int DEFAULT_TIMEOUT_SECONDS = 60;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path userConfig;
    private final Path projectConfig;

    public HookConfigLoader(Path userConfig, Path projectConfig) {
        this.userConfig = userConfig;
        this.projectConfig = projectConfig;
    }

    public static HookConfigLoader forProject(Path home, Path projectDir) {
        return new HookConfigLoader(
                home.resolve(".paicli").resolve(FILE_NAME),
                projectConfigPath(projectDir));
    }

    /** 项目级配置的位置；ToolRegistry 用它拒绝模型写这个文件。 */
    public static Path projectConfigPath(Path projectDir) {
        return projectDir.toAbsolutePath().normalize().resolve(".paicli").resolve(FILE_NAME);
    }

    public HookConfig load() {
        List<HookDefinition> definitions = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        readInto(userConfig, HookDefinition.Scope.USER, definitions, warnings);
        // 用户级和项目级指向同一个文件时（在 home 目录下启动）只读一次，否则每条 hook 都会跑两遍
        if (projectConfig != null && !sameFile(userConfig, projectConfig)) {
            readInto(projectConfig, HookDefinition.Scope.PROJECT, definitions, warnings);
        }
        return new HookConfig(definitions, warnings);
    }

    private static void readInto(Path file, HookDefinition.Scope scope,
                                 List<HookDefinition> definitions, List<String> warnings) {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(Files.readString(file));
        } catch (IOException e) {
            warnings.add(file + " 读取失败，已忽略整个文件：" + e.getMessage());
            return;
        }
        if (root == null || !root.isObject()) {
            warnings.add(file + " 不是 JSON 对象，已忽略");
            return;
        }
        JsonNode events = root.has("hooks") ? root.get("hooks") : root;
        if (!events.isObject()) {
            warnings.add(file + " 的 hooks 不是对象，已忽略");
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = events.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getKey().startsWith("$")) {
                continue; // $schema 之类
            }
            Optional<HookEvent> event = HookEvent.fromConfigName(field.getKey());
            if (event.isEmpty()) {
                warnings.add(file + "：不支持的事件 " + field.getKey() + "，已跳过（支持 "
                        + supportedEventNames() + "）");
                continue;
            }
            readGroups(file, scope, event.get(), field.getValue(), definitions, warnings);
        }
    }

    private static void readGroups(Path file, HookDefinition.Scope scope, HookEvent event, JsonNode groups,
                                   List<HookDefinition> definitions, List<String> warnings) {
        if (!groups.isArray()) {
            warnings.add(file + "：" + event.configName() + " 应该是数组，已跳过");
            return;
        }
        for (JsonNode group : groups) {
            String matcher = group.path("matcher").isTextual() ? group.path("matcher").asText().trim() : "";
            Pattern compiled = null;
            if (event.usesMatcher() && !matcher.isEmpty() && !"*".equals(matcher)) {
                try {
                    compiled = Pattern.compile(matcher);
                } catch (PatternSyntaxException e) {
                    warnings.add(file + "：" + event.configName() + " 的 matcher「" + matcher
                            + "」不是合法的正则，这一组已跳过");
                    continue;
                }
            }
            JsonNode hooks = group.path("hooks");
            if (!hooks.isArray()) {
                warnings.add(file + "：" + event.configName() + " 有一组缺少 hooks 数组，已跳过");
                continue;
            }
            for (JsonNode hook : hooks) {
                String type = hook.path("type").asText("command");
                if (!"command".equals(type)) {
                    warnings.add(file + "：" + event.configName() + " 里有 type=" + type
                            + " 的 hook，目前只支持 command，已跳过");
                    continue;
                }
                String command = hook.path("command").asText("").trim();
                if (command.isEmpty()) {
                    warnings.add(file + "：" + event.configName() + " 里有一条 hook 没写 command，已跳过");
                    continue;
                }
                int timeout = hook.path("timeout").asInt(DEFAULT_TIMEOUT_SECONDS);
                if (timeout <= 0) {
                    timeout = DEFAULT_TIMEOUT_SECONDS;
                }
                definitions.add(new HookDefinition(event, matcher, command, timeout, scope, file, compiled));
            }
        }
    }

    private static String supportedEventNames() {
        StringBuilder names = new StringBuilder();
        for (HookEvent event : HookEvent.values()) {
            if (!names.isEmpty()) {
                names.append(" / ");
            }
            names.append(event.configName());
        }
        return names.toString();
    }

    private static boolean sameFile(Path a, Path b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize())) {
            return true;
        }
        try {
            return Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b);
        } catch (IOException e) {
            return false;
        }
    }
}

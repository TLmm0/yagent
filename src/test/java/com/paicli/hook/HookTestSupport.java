package com.paicli.hook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 测试里拼 hooks.json、写 hook 脚本的小工具。脚本用真的 bash 跑：hook 的约定（退出码、stdin、stderr）
 * 就是和进程打交道，拿替身测不出管道、超时这些问题。
 */
public final class HookTestSupport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HookTestSupport() {
    }

    /** 一条 hook：事件名、matcher（null 表示不写）、命令、超时（0 表示用默认）。 */
    public record HookSpec(String event, String matcher, String command, int timeoutSeconds) {
        public static HookSpec of(String event, String matcher, String command) {
            return new HookSpec(event, matcher, command, 0);
        }
    }

    /** 把脚本写进 dir，返回能直接放进 hooks.json 的命令。 */
    public static String script(Path dir, String name, String body) throws IOException {
        Path file = dir.resolve(name);
        Files.writeString(file, "#!/bin/bash\n" + body + "\n");
        return "bash '" + file.toAbsolutePath() + "'";
    }

    /** 按 Claude Code 格式写 hooks.json。 */
    public static Path writeConfig(Path file, HookSpec... specs) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode hooks = root.putObject("hooks");
        for (HookSpec spec : specs) {
            ArrayNode groups = hooks.has(spec.event())
                    ? (ArrayNode) hooks.get(spec.event())
                    : hooks.putArray(spec.event());
            ObjectNode group = groups.addObject();
            if (spec.matcher() != null) {
                group.put("matcher", spec.matcher());
            }
            ObjectNode hook = group.putArray("hooks").addObject();
            hook.put("type", "command");
            hook.put("command", spec.command());
            if (spec.timeoutSeconds() > 0) {
                hook.put("timeout", spec.timeoutSeconds());
            }
        }
        Files.createDirectories(file.getParent());
        Files.writeString(file, root.toPrettyString());
        return file;
    }

    /** 只用一份用户级配置的 HookRunner，项目根是 projectDir。 */
    public static HookRunner runner(Path projectDir, HookSpec... specs) throws IOException {
        Path config = writeConfig(projectDir.resolve("test-user-hooks").resolve("hooks.json"), specs);
        return new HookRunner(new HookConfigLoader(config, null).load(), projectDir);
    }
}

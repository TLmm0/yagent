package com.paicli.hook;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HookConfigLoaderTest {

    @TempDir
    Path tempDir;

    /** Claude Code settings 里那段 hooks 原样拷过来就能用：事件、matcher、超时都读对。 */
    @Test
    void readsClaudeCodeFormat() throws Exception {
        Path file = tempDir.resolve("hooks.json");
        Files.writeString(file, """
                { "hooks": {
                    "PreToolUse": [ { "matcher": "execute_command|write_file",
                                      "hooks": [ { "type": "command", "command": "./check.sh", "timeout": 30 } ] } ],
                    "SessionStart": [ { "hooks": [ { "type": "command", "command": "cat rules.md" } ] } ] } }
                """);

        HookConfig config = new HookConfigLoader(file, null).load();

        assertEquals(List.of(), config.warnings());
        HookDefinition pre = config.forEvent(HookEvent.PRE_TOOL_USE).get(0);
        assertEquals("./check.sh", pre.command());
        assertEquals(30, pre.timeoutSeconds());
        assertTrue(pre.matches("write_file"));
        assertFalse(pre.matches("read_file"), "按正则整串匹配，不是包含");
        HookDefinition start = config.forEvent(HookEvent.SESSION_START).get(0);
        assertEquals(HookConfigLoader.DEFAULT_TIMEOUT_SECONDS, start.timeoutSeconds());
        assertTrue(start.matches("startup"), "没写 matcher 时匹配全部");
    }

    /** 只写了事件表、没有外层 hooks 的文件也接受。 */
    @Test
    void readsBareEventMap() throws Exception {
        Path file = tempDir.resolve("hooks.json");
        Files.writeString(file, """
                { "Stop": [ { "hooks": [ { "type": "command", "command": "notify-send done" } ] } ] }
                """);

        HookConfig config = new HookConfigLoader(file, null).load();

        assertEquals(1, config.forEvent(HookEvent.STOP).size());
    }

    /** 用户级在前、项目级在后，来源各自标清楚。 */
    @Test
    void mergesUserThenProjectConfig() throws Exception {
        Path user = HookTestSupport.writeConfig(tempDir.resolve("home/.paicli/hooks.json"),
                HookTestSupport.HookSpec.of("PreToolUse", null, "user-hook"));
        Path project = HookTestSupport.writeConfig(tempDir.resolve("project/.paicli/hooks.json"),
                HookTestSupport.HookSpec.of("PreToolUse", null, "project-hook"));

        HookConfig config = new HookConfigLoader(user, project).load();

        List<HookDefinition> pre = config.forEvent(HookEvent.PRE_TOOL_USE);
        assertEquals(List.of("user-hook", "project-hook"), pre.stream().map(HookDefinition::command).toList());
        assertEquals(HookDefinition.Scope.USER, pre.get(0).scope());
        assertEquals(HookDefinition.Scope.PROJECT, pre.get(1).scope());
        assertEquals(1, config.count(HookDefinition.Scope.PROJECT));
    }

    /** 在 home 目录下启动时用户级和项目级是同一个文件，只能读一次，否则每条 hook 跑两遍。 */
    @Test
    void sameFileIsLoadedOnce() throws Exception {
        Path file = HookTestSupport.writeConfig(tempDir.resolve(".paicli/hooks.json"),
                HookTestSupport.HookSpec.of("Stop", null, "echo done"));

        HookConfig config = new HookConfigLoader(file, file).load();

        assertEquals(1, config.definitions().size());
    }

    /** 写错的部分跳过并给出警告，其余照常加载；不能因为一处写错就整份失效，也不能悄悄当它不存在。 */
    @Test
    void skipsInvalidEntriesWithWarnings() throws Exception {
        Path file = tempDir.resolve("hooks.json");
        Files.writeString(file, """
                { "hooks": {
                    "PreCompact": [ { "hooks": [ { "type": "command", "command": "x" } ] } ],
                    "PreToolUse": [
                        { "matcher": "write_file(", "hooks": [ { "type": "command", "command": "bad-regex" } ] },
                        { "hooks": [ { "type": "prompt", "prompt": "check it" } ] },
                        { "hooks": [ { "type": "command" } ] },
                        { "matcher": "edit_file", "hooks": [ { "type": "command", "command": "good" } ] } ] } }
                """);

        HookConfig config = new HookConfigLoader(file, null).load();

        assertEquals(List.of("good"), config.definitions().stream().map(HookDefinition::command).toList());
        String warnings = String.join("\n", config.warnings());
        assertTrue(warnings.contains("PreCompact"), warnings);
        assertTrue(warnings.contains("write_file("), warnings);
        assertTrue(warnings.contains("type=prompt"), warnings);
        assertTrue(warnings.contains("没写 command"), warnings);
    }

    @Test
    void missingFilesGiveEmptyConfigAndBrokenJsonWarns() throws Exception {
        assertTrue(new HookConfigLoader(tempDir.resolve("none.json"), tempDir.resolve("none2.json")).load().isEmpty());

        Path broken = tempDir.resolve("broken.json");
        Files.writeString(broken, "{ \"hooks\": ");
        HookConfig config = new HookConfigLoader(broken, null).load();

        assertTrue(config.isEmpty());
        assertEquals(1, config.warnings().size());
    }
}

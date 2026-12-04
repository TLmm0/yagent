package com.paicli.hook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.hook.HookTestSupport.HookSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用真的 bash 脚本验证退出码、stdout / stderr、stdin、超时这些和 Claude Code 一致的约定。
 */
class HookRunnerTest {

    @TempDir
    Path tempDir;

    @Test
    void plainStdoutIsContextOnlyForSessionStartAndPrompt() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                HookSpec.of("SessionStart", null, "echo 'rules: run tests before finishing'"),
                HookSpec.of("PreToolUse", null, "echo 'just some log line'"));

        assertEquals("rules: run tests before finishing", runner.sessionStart("startup").context());
        HookResult pre = runner.preToolUse("read_file", "call-1", "{\"path\":\"a.txt\"}");
        assertFalse(pre.blocked());
        assertEquals("", pre.context(), "PreToolUse 的纯文本 stdout 不当上下文，和 Claude Code 一致");
    }

    @Test
    void exitCodeTwoBlocksWithStderrAsReason() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                HookSpec.of("PreToolUse", "execute_command", "echo 'rm is not allowed here' >&2; exit 2"));

        HookResult result = runner.preToolUse("execute_command", "c1", "{\"command\":\"rm -rf build\"}");

        assertTrue(result.blocked());
        assertEquals("rm is not allowed here", result.reason());
    }

    /** 其他非 0 退出码只警告不拦：写错的 hook 不该把工具全挡住。 */
    @Test
    void otherNonZeroExitWarnsButDoesNotBlock() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                HookSpec.of("PreToolUse", null, "echo boom >&2; exit 1"));
        List<String> notices = new CopyOnWriteArrayList<>();
        runner.setNotifier(notices::add);

        HookResult result = runner.preToolUse("read_file", "c1", "{}");

        assertFalse(result.blocked());
        assertEquals(1, notices.size(), notices.toString());
        assertTrue(notices.get(0).contains("退出码 1") && notices.get(0).contains("boom"), notices.get(0));
    }

    @Test
    void jsonPermissionDenyBlocksButAllowCannotApprove() throws Exception {
        HookRunner deny = HookTestSupport.runner(tempDir.resolve("deny"), HookSpec.of("PreToolUse", null,
                "echo '{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"permissionDecision\":\"deny\",\"permissionDecisionReason\":\"protected file\"}}'"));
        HookRunner allow = HookTestSupport.runner(tempDir.resolve("allow"), HookSpec.of("PreToolUse", null,
                "echo '{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\",\"permissionDecision\":\"allow\"}}'"));

        HookResult denied = deny.preToolUse("write_file", "c1", "{}");
        HookResult allowed = allow.preToolUse("write_file", "c1", "{}");

        assertTrue(denied.blocked());
        assertEquals("protected file", denied.reason());
        // allow 不拦也不会有别的效果：审批由 HITL 决定，hook 不能替用户点同意
        assertEquals(HookResult.NONE, allowed);
    }

    @Test
    void jsonDecisionBlockAndAdditionalContext() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                HookSpec.of("Stop", null, "echo '{\"decision\":\"block\",\"reason\":\"run the tests first\"}'"),
                HookSpec.of("UserPromptSubmit", null,
                        "echo '{\"hookSpecificOutput\":{\"hookEventName\":\"UserPromptSubmit\","
                                + "\"additionalContext\":\"current branch: main\"}}'"));

        HookResult stop = runner.stop(false, false, "done");
        HookResult prompt = runner.userPromptSubmit("hi");

        assertTrue(stop.blocked());
        assertEquals("run the tests first", stop.reason());
        assertFalse(prompt.blocked());
        assertEquals("current branch: main", prompt.context());
    }

    /** SessionStart 能注入，但拦不住：退出码 2 只给一行警告。 */
    @Test
    void sessionStartCannotBlock() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                HookSpec.of("SessionStart", null, "echo nope >&2; exit 2"));
        List<String> notices = new CopyOnWriteArrayList<>();
        runner.setNotifier(notices::add);

        HookResult result = runner.sessionStart("startup");

        assertFalse(result.blocked());
        assertTrue(notices.get(0).contains("不能拦截"), notices.toString());
    }

    @Test
    void matcherIsFullRegexAndStarMatchesEverything() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                HookSpec.of("PreToolUse", "write_file|edit_file", "echo blocked >&2; exit 2"),
                HookSpec.of("PostToolUse", "*",
                        "echo '{\"additionalContext\":\"post ran\"}'"));

        assertFalse(runner.preToolUse("execute_command", "c1", "{}").blocked());
        assertFalse(runner.preToolUse("write_file_backup", "c1", "{}").blocked(), "整串匹配，不是前缀匹配");
        assertTrue(runner.preToolUse("edit_file", "c1", "{}").blocked());
        assertEquals("post ran", runner.postToolUse("mcp__github__search", "c1", "{}", "ok", true).context());
    }

    /** stdin 字段名和 Claude Code 一致，现成脚本才能直接用；工作目录和环境变量指向项目根。 */
    @Test
    void stdinPayloadMatchesClaudeCodeFields() throws Exception {
        String command = HookTestSupport.script(tempDir, "dump.sh",
                "cat > \"$PAICLI_PROJECT_DIR/payload.json\"; pwd > \"$CLAUDE_PROJECT_DIR/cwd.txt\"");
        HookRunner runner = HookTestSupport.runner(tempDir, HookSpec.of("PostToolUse", null, command));
        runner.bindSession("session-42", tempDir.resolve("ledger.jsonl"));

        runner.postToolUse("execute_command", "call-7", "{\"command\":\"mvn test\"}", "BUILD SUCCESS", true);

        JsonNode payload = new ObjectMapper().readTree(Files.readString(tempDir.resolve("payload.json")));
        assertEquals("PostToolUse", payload.path("hook_event_name").asText());
        assertEquals("session-42", payload.path("session_id").asText());
        assertTrue(payload.path("transcript_path").asText().endsWith("ledger.jsonl"));
        assertEquals(tempDir.toAbsolutePath().normalize().toString(), payload.path("cwd").asText());
        assertEquals("execute_command", payload.path("tool_name").asText());
        assertEquals("mvn test", payload.path("tool_input").path("command").asText(), "tool_input 是解析后的对象");
        assertEquals("call-7", payload.path("tool_use_id").asText());
        assertEquals("BUILD SUCCESS", payload.path("tool_response").path("output").asText());
        assertTrue(payload.path("tool_response").path("success").asBoolean());
        assertEquals(tempDir.toRealPath().toString(), Path.of(Files.readString(tempDir.resolve("cwd.txt")).strip())
                .toRealPath().toString());
    }

    /** 超时强制结束整个进程树（bash 起的 sleep 也要杀），不拦截，给出警告。 */
    @Test
    void timeoutKillsHookAndDoesNotBlock() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                new HookSpec("PreToolUse", null, "sleep 30; exit 2", 1));
        List<String> notices = new CopyOnWriteArrayList<>();
        runner.setNotifier(notices::add);

        long started = System.nanoTime();
        HookResult result = runner.preToolUse("read_file", "c1", "{}");
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertFalse(result.blocked());
        assertTrue(elapsedMillis < 10_000, "超时后应立即返回，实际 " + elapsedMillis + "ms");
        assertTrue(notices.get(0).contains("超过 1 秒"), notices.toString());
    }

    @Test
    void longOutputIsCapped() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                HookSpec.of("SessionStart", null, "head -c 20000 /dev/zero | tr '\\0' 'a'"));

        String context = runner.sessionStart("startup").context();

        assertTrue(context.length() < 10_200, "length=" + context.length());
        assertTrue(context.contains("已截断"), "截断要写明，不能让模型以为是完整内容");
    }

    @Test
    void switchOffPropertyDisablesAllHooks() throws Exception {
        HookRunner runner = HookTestSupport.runner(tempDir,
                HookSpec.of("PreToolUse", null, "exit 2"));
        String previous = System.getProperty(HookRunner.SWITCH_PROPERTY);
        System.setProperty(HookRunner.SWITCH_PROPERTY, "off");
        try {
            assertFalse(runner.active());
            assertFalse(runner.preToolUse("read_file", "c1", "{}").blocked());
            assertTrue(runner.startupSummary().contains("关闭"), runner.startupSummary());
        } finally {
            restore(HookRunner.SWITCH_PROPERTY, previous);
        }
    }

    @Test
    void stopContinuationLimitDefaultsToThreeAndCanBeOverridden() {
        String previous = System.getProperty(HookRunner.STOP_MAX_PROPERTY);
        try {
            System.clearProperty(HookRunner.STOP_MAX_PROPERTY);
            assertEquals(3, HookRunner.stopContinuationLimit());
            System.setProperty(HookRunner.STOP_MAX_PROPERTY, "1");
            assertEquals(1, HookRunner.stopContinuationLimit());
            System.setProperty(HookRunner.STOP_MAX_PROPERTY, "abc");
            assertEquals(3, HookRunner.stopContinuationLimit());
        } finally {
            restore(HookRunner.STOP_MAX_PROPERTY, previous);
        }
    }

    @Test
    void disabledRunnerDoesNothing() {
        HookRunner runner = HookRunner.disabled();

        assertFalse(runner.active());
        assertEquals(HookResult.NONE, runner.preToolUse("write_file", "c1", "{}"));
        assertEquals("", runner.startupSummary());
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}

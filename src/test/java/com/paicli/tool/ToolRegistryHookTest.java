package com.paicli.tool;

import com.paicli.hook.HookRunner;
import com.paicli.hook.HookTestSupport;
import com.paicli.hook.HookTestSupport.HookSpec;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PreToolUse / PostToolUse 包在 {@link ToolRegistry#executeTools} 的每一次调用外面；
 * 模型不能写 .paicli/hooks.json。
 */
class ToolRegistryHookTest {

    @TempDir
    Path tempDir;

    private String previousAuditDir;
    private Path project;

    @BeforeEach
    void setUp() throws Exception {
        previousAuditDir = System.getProperty("paicli.audit.dir");
        System.setProperty("paicli.audit.dir", tempDir.resolve("audit").toString());
        project = Files.createDirectories(tempDir.resolve("project"));
    }

    @AfterEach
    void tearDown() {
        if (previousAuditDir == null) {
            System.clearProperty("paicli.audit.dir");
        } else {
            System.setProperty("paicli.audit.dir", previousAuditDir);
        }
    }

    /** 被 PreToolUse 拦下的调用不执行，原因作为失败结果回给模型，并和策略拒绝一样记审计。 */
    @Test
    void preToolUseBlockPreventsExecutionAndIsAudited() throws Exception {
        ToolRegistry registry = registry(
                HookSpec.of("PreToolUse", "write_file", "echo 'writes are frozen today' >&2; exit 2"));

        ToolExecutionResult result = execute(registry, "write_file", "{\"path\":\"a.txt\",\"content\":\"x\"}");

        assertFalse(result.successful());
        assertTrue(result.result().contains("PreToolUse hook 拒绝执行 write_file"), result.result());
        assertTrue(result.result().contains("writes are frozen today"), result.result());
        assertFalse(Files.exists(project.resolve("a.txt")), "被拦下的写入不能落盘");
        String audit = readAudit();
        assertTrue(audit.contains("\"approver\":\"hook\"") && audit.contains("\"outcome\":\"deny\""), audit);
    }

    /** PostToolUse 的输出放在 hookNote 里，写进历史时拼在 untrusted 包裹外面。 */
    @Test
    void postToolUseFeedbackGoesToHookNoteOutsideUntrustedWrapper() throws Exception {
        Files.writeString(project.resolve("notes.txt"), "hello");
        ToolRegistry registry = registry(HookSpec.of("PostToolUse", "read_file",
                "echo '{\"hookSpecificOutput\":{\"hookEventName\":\"PostToolUse\",\"additionalContext\":\"LINT_OK\"}}'"));

        ToolExecutionResult result = execute(registry, "read_file", "{\"path\":\"notes.txt\"}");

        assertTrue(result.successful(), result.result());
        assertFalse(result.result().contains("LINT_OK"), "hook 输出不混进工具结果本身");
        assertTrue(result.hookNote().contains("LINT_OK") && result.hookNote().contains("PostToolUse"), result.hookNote());
        assertTrue(result.historyContent().endsWith(result.hookNote()));
    }

    /** decision=block 的 PostToolUse 是反馈：工具已经执行，原因交给模型。 */
    @Test
    void postToolUseBlockIsFeedbackNotRollback() throws Exception {
        ToolRegistry registry = registry(HookSpec.of("PostToolUse", "write_file",
                "echo '{\"decision\":\"block\",\"reason\":\"formatter found 2 problems\"}'"));

        ToolExecutionResult result = execute(registry, "write_file", "{\"path\":\"b.txt\",\"content\":\"y\"}");

        assertTrue(Files.exists(project.resolve("b.txt")), "工具已经执行过");
        assertTrue(result.hookNote().contains("formatter found 2 problems"), result.hookNote());
    }

    /**
     * 和 Claude Code 一样，PostToolUse 只在成功后触发。成功与否按 ToolOutput.successful 判断：
     * 策略拒绝、审批拒绝、执行异常这些都算失败。
     */
    @Test
    void postToolUseDoesNotRunWhenToolFails() throws Exception {
        String command = HookTestSupport.script(tempDir, "mark.sh", "touch '" + tempDir.resolve("post-ran") + "'");
        ToolRegistry registry = registry(HookSpec.of("PostToolUse", null, command));

        ToolExecutionResult result = execute(registry, "write_file", "{\"path\":\"../escape.txt\",\"content\":\"x\"}");

        assertFalse(result.successful());
        assertFalse(Files.exists(tempDir.resolve("post-ran")));
        assertFalse(result.hasHookNote());
    }

    /** 模型不能写 hook 配置：执行时和审批前的预检都是策略拒绝，大小写不同的写法也算。 */
    @Test
    void modelCannotWriteProjectHookConfig() throws Exception {
        ToolRegistry registry = registry();
        Path hooksJson = project.resolve(".paicli/hooks.json");

        ToolExecutionResult write = execute(registry, "write_file",
                "{\"path\":\".paicli/hooks.json\",\"content\":\"{}\"}");
        assertFalse(write.successful());
        assertTrue(write.result().contains("策略拒绝"), write.result());
        assertFalse(Files.exists(hooksJson));

        Files.createDirectories(hooksJson.getParent());
        Files.writeString(hooksJson, "{\"hooks\":{}}");
        ToolExecutionResult edit = execute(registry, "edit_file",
                "{\"path\":\".paicli/hooks.json\",\"old_string\":\"{}\",\"new_string\":\"{\\\"x\\\":1}\"}");
        assertFalse(edit.successful());
        assertEquals("{\"hooks\":{}}", Files.readString(hooksJson), "内容不能被改");

        assertNotNull(registry.precheckPolicy("write_file", "{\"path\":\".paicli/hooks.json\",\"content\":\"{}\"}"));
        assertNotNull(registry.precheckPolicy("edit_file", "{\"path\":\".PAICLI/Hooks.json\"}"));
        assertEquals(null, registry.precheckPolicy("write_file", "{\"path\":\".paicli/other.json\",\"content\":\"{}\"}"));
    }

    @Test
    void registryWithoutHooksBehavesAsBefore() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());

        ToolExecutionResult result = execute(registry, "write_file", "{\"path\":\"c.txt\",\"content\":\"z\"}");

        assertTrue(result.successful(), result.result());
        assertFalse(result.hasHookNote());
        assertFalse(registry.hooks().active());
    }

    private ToolRegistry registry(HookSpec... specs) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        HookRunner hooks = specs.length == 0 ? HookRunner.disabled() : HookTestSupport.runner(project, specs);
        registry.setHooks(hooks);
        return registry;
    }

    private static ToolExecutionResult execute(ToolRegistry registry, String name, String args) {
        List<ToolExecutionResult> results = registry.executeTools(List.of(new ToolInvocation("call-1", name, args)));
        assertEquals(1, results.size());
        return results.get(0);
    }

    private String readAudit() throws Exception {
        Path auditDir = tempDir.resolve("audit");
        try (Stream<Path> files = Files.list(auditDir)) {
            StringBuilder content = new StringBuilder();
            for (Path file : files.toList()) {
                content.append(Files.readString(file));
            }
            return content.toString();
        }
    }
}

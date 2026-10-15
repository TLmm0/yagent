package com.paicli.hitl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.paicli.browser.BrowserGuard;
import com.paicli.browser.BrowserSession;
import com.paicli.browser.SensitivePagePolicy;
import com.paicli.mcp.protocol.McpToolDescriptor;
import com.paicli.policy.AuditLog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class HitlToolRegistryTest {

    // ------------------ 旁路行为（原有测试保留） ------------------

    /**
     * 审批关闭时直接透传给父 registry，不做拦截。
     */
    @Test
    void disabledHitlPassesThroughToParent() {
        TerminalHitlHandler handler = new TerminalHitlHandler(false);
        HitlToolRegistry registry = new HitlToolRegistry(handler);

        assertFalse(handler.isEnabled());
        handler.setEnabled(true);
        // list_dir 不是危险工具，HITL 启用也应直接通过
        String result = registry.executeTool("list_dir", "{\"path\": \".\"}");
        assertNotNull(result);
        assertFalse(result.startsWith("[HITL]"));
    }

    /**
     * getter 返回注入的 handler。
     */
    @Test
    void hitlHandlerIsReturnedFromGetter() {
        TerminalHitlHandler handler = new TerminalHitlHandler(false);
        HitlToolRegistry registry = new HitlToolRegistry(handler);
        assertSame(handler, registry.getHitlHandler());
    }

    /**
     * 开关可以来回切换。
     */
    @Test
    void enableAndDisableHitl() {
        TerminalHitlHandler handler = new TerminalHitlHandler(false);
        assertFalse(handler.isEnabled());
        handler.setEnabled(true);
        assertTrue(handler.isEnabled());
        handler.setEnabled(false);
        assertFalse(handler.isEnabled());
    }

    /**
     * 清空全部放行状态后恢复逐次审批。
     */
    @Test
    void clearApprovedAllResetsState() {
        TerminalHitlHandler handler = new TerminalHitlHandler(true);
        handler.clearApprovedAll();
        assertTrue(handler.isEnabled());
    }

    // ------------------ 开启 HITL 后的决策分支（新增） ------------------

    /**
     * 拒绝时工具不执行，并返回拒绝说明给模型。
     * 关键：真的没有落盘/没有执行，不只是返回一句话。
     */
    @Test
    void rejectedDecisionBlocksExecutionAndReturnsRejectMessage(@TempDir Path tempDir) throws Exception {
        Path target = tempDir.resolve("should-not-exist.txt");
        StubHandler stub = new StubHandler(req -> ApprovalResult.reject("too risky"));
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("write_file",
                "{\"path\":\"" + target.toString().replace("\\", "\\\\") + "\",\"content\":\"x\"}");

        assertTrue(result.startsWith("[HITL]"), "结果应为 HITL 拒绝消息: " + result);
        assertTrue(result.contains("too risky"));
        assertFalse(Files.exists(target), "拒绝后文件不应被创建");
        assertEquals(1, stub.requestCount(), "应只发起一次审批");
    }

    /**
     * 跳过同样阻止执行。
     */
    @Test
    void skippedDecisionBlocksExecution(@TempDir Path tempDir) {
        Path target = tempDir.resolve("skipped.txt");
        StubHandler stub = new StubHandler(req -> ApprovalResult.skip());
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("write_file",
                "{\"path\":\"" + target.toString().replace("\\", "\\\\") + "\",\"content\":\"x\"}");

        assertTrue(result.startsWith("[HITL]"), "结果应为 HITL 跳过消息: " + result);
        assertTrue(result.contains("跳过"));
        assertFalse(Files.exists(target));
    }

    /**
     * 批准后用原始参数执行。
     */
    @Test
    void approvedDecisionExecutesToolWithOriginalArgs(@TempDir Path tempDir) throws Exception {
        Path target = tempDir.resolve("approved.txt");
        StubHandler stub = new StubHandler(req -> ApprovalResult.approve());
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("write_file",
                "{\"path\":\"" + target.toString().replace("\\", "\\\\") + "\",\"content\":\"approved\"}");

        assertFalse(result.startsWith("[HITL]"));
        assertTrue(Files.exists(target));
        assertEquals("approved", Files.readString(target));
    }

    /**
     * 选择修改后，用人工改过的参数执行。
     */
    @Test
    void modifiedDecisionExecutesToolWithModifiedArgs(@TempDir Path tempDir) throws Exception {
        Path original = tempDir.resolve("original.txt");
        Path modified = tempDir.resolve("modified.txt");

        String modifiedArgs = "{\"path\":\"" + modified.toString().replace("\\", "\\\\") + "\",\"content\":\"modified!\"}";
        StubHandler stub = new StubHandler(req -> ApprovalResult.modify(modifiedArgs));
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("write_file",
                "{\"path\":\"" + original.toString().replace("\\", "\\\\") + "\",\"content\":\"oops\"}");

        assertFalse(result.startsWith("[HITL]"), "MODIFIED 应实际执行工具: " + result);
        assertFalse(Files.exists(original), "原始路径不应被写入");
        assertTrue(Files.exists(modified), "修改后的路径应被写入");
        assertEquals("modified!", Files.readString(modified));
    }

    /**
     * 全部放行后照常执行。
     */
    @Test
    void approvedAllDecisionExecutesTool(@TempDir Path tempDir) throws Exception {
        Path target = tempDir.resolve("approved-all.txt");
        StubHandler stub = new StubHandler(req -> ApprovalResult.approveAll());
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("write_file",
                "{\"path\":\"" + target.toString().replace("\\", "\\\\") + "\",\"content\":\"ok\"}");

        assertFalse(result.startsWith("[HITL]"));
        assertTrue(Files.exists(target));
    }

    /**
     * MCP 的 server 级放行后照常执行。
     */
    @Test
    void approvedAllByServerDecisionExecutesMcpTool() {
        StubHandler stub = new StubHandler(req -> ApprovalResult.approveAllByServer());
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registerMcpTool(registry, "chrome-devtools", "navigate_page", args -> "navigated");

        String result = registry.executeTool("mcp__chrome-devtools__navigate_page",
                "{\"url\":\"https://example.com\"}");

        assertEquals("navigated", result);
        assertEquals(1, stub.requestCount());
    }

    /**
     * 同 server 的后续调用命中缓存，不再弹审批。
     */
    @Test
    void approvedAllByServerCacheSkipsApprovalForSameMcpServer() {
        StubHandler stub = new StubHandler(req -> {
            throw new AssertionError("server 维度已放行后不应再次触发审批");
        });
        stub.approveServer("chrome-devtools");
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registerMcpTool(registry, "chrome-devtools", "click", args -> "clicked");

        String result = registry.executeTool("mcp__chrome-devtools__click", "{\"uid\":\"1\"}");

        assertEquals("clicked", result);
        assertEquals(0, stub.requestCount());
    }

    /**
     * 敏感浏览器工具绕过 server 级缓存，仍要逐次确认。
     * 敏感页面上的写操作风险太高，不能被之前的全部放行覆盖。
     */
    @Test
    void sensitiveBrowserToolBypassesApprovedAllByServerCache(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://example.com/admin/*\n");
        BrowserSession session = new BrowserSession();
        session.switchToShared("http://127.0.0.1:9222");
        session.recordOpenedTab("page-1");
        session.rememberNavigation("https://example.com/admin/users");
        StubHandler stub = new StubHandler(req -> ApprovalResult.approve());
        stub.approveServer("chrome-devtools");
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setBrowserGuard(new BrowserGuard(session, new SensitivePagePolicy(rules)));
        registerMcpTool(registry, "chrome-devtools", "click", args -> "clicked");

        String result = registry.executeTool("mcp__chrome-devtools__click", "{\"uid\":\"1\"}");

        assertEquals("clicked", result);
        assertEquals(1, stub.requestCount());
        assertNotNull(stub.received.get(0).sensitiveNotice());
    }

    /**
     * 非危险工具即便开着审批也不弹窗。
     * 只读操作弹审批会让用户疲劳，最终导致无脑批准。
     */
    @Test
    void nonDangerousToolSkipsApprovalEvenWhenEnabled() {
        StubHandler stub = new StubHandler(req -> {
            throw new AssertionError("non-dangerous 工具不应触发审批");
        });
        HitlToolRegistry registry = new HitlToolRegistry(stub);

        String result = registry.executeTool("list_dir", "{\"path\":\".\"}");
        assertFalse(result.startsWith("[HITL]"));
        assertEquals(0, stub.requestCount());
    }

    // ------------------ 审批前的策略预检 ------------------

    /**
     * 注定被 CommandGuard 拒绝的命令不弹审批：点了同意也执行不了，只会让人以为自己授权过。
     * 拒绝消息和审计记录要和执行时的策略拒绝一致（approver=policy）。
     */
    @Test
    void commandDeniedByPolicyIsRejectedWithoutApproval(@TempDir Path tempDir) {
        String previous = System.getProperty("paicli.audit.dir");
        System.setProperty("paicli.audit.dir", tempDir.resolve("audit").toString());
        try {
            StubHandler stub = new StubHandler(req -> {
                throw new AssertionError("策略注定拒绝的命令不应弹审批");
            });
            HitlToolRegistry registry = new HitlToolRegistry(stub);

            String result = registry.executeTool("execute_command", "{\"command\":\"sudo ls\"}");

            assertTrue(result.startsWith("🛡️ 策略拒绝"), "应直接返回策略拒绝: " + result);
            assertTrue(result.contains("sudo"));
            assertEquals(0, stub.requestCount());
            List<AuditLog.AuditEntry> recent = registry.getAuditLog().readRecent(10);
            assertEquals(1, recent.size());
            assertEquals(AuditLog.OUTCOME_DENY, recent.get(0).outcome());
            assertEquals(AuditLog.APPROVER_POLICY, recent.get(0).approver());
        } finally {
            if (previous == null) {
                System.clearProperty("paicli.audit.dir");
            } else {
                System.setProperty("paicli.audit.dir", previous);
            }
        }
    }

    /**
     * 写到项目根外的 write_file 同样不弹审批，也不落盘。
     */
    @Test
    void writeOutsideProjectRootIsRejectedWithoutApproval(@TempDir Path tempDir) throws Exception {
        Path projectRoot = Files.createDirectories(tempDir.resolve("project"));
        Path outside = tempDir.resolve("outside.txt");
        StubHandler stub = new StubHandler(req -> {
            throw new AssertionError("路径越界的写入不应弹审批");
        });
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setProjectPath(projectRoot.toString());

        String result = registry.executeTool("write_file",
                "{\"path\":\"" + outside.toString().replace("\\", "\\\\") + "\",\"content\":\"x\"}");

        assertTrue(result.startsWith("🛡️ 策略拒绝"), "应直接返回策略拒绝: " + result);
        assertTrue(result.contains("路径越界"));
        assertFalse(Files.exists(outside));
        assertEquals(0, stub.requestCount());
    }

    @Test
    void createProjectEscapingRootIsRejectedWithoutApproval(@TempDir Path tempDir) throws Exception {
        Path projectRoot = Files.createDirectories(tempDir.resolve("project"));
        StubHandler stub = new StubHandler(req -> {
            throw new AssertionError("路径越界的 create_project 不应弹审批");
        });
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setProjectPath(projectRoot.toString());

        String result = registry.executeTool("create_project", "{\"name\":\"../escaped\",\"type\":\"java\"}");

        assertTrue(result.startsWith("🛡️ 策略拒绝"), "应直接返回策略拒绝: " + result);
        assertFalse(Files.exists(tempDir.resolve("escaped")));
        assertEquals(0, stub.requestCount());
    }

    /**
     * 预检只拦注定被拒的调用，普通命令照常弹审批。
     */
    @Test
    void commandPassingPolicyStillRequiresApproval() {
        StubHandler stub = new StubHandler(req -> ApprovalResult.reject("not now"));
        HitlToolRegistry registry = new HitlToolRegistry(stub);

        String result = registry.executeTool("execute_command", "{\"command\":\"echo hi\"}");

        assertTrue(result.startsWith("[HITL]"), "应走到人工审批: " + result);
        assertEquals(1, stub.requestCount());
    }

    /**
     * 预检之后，用户在审批里把参数改到项目根外，执行时那道检查照样拒绝。
     * 这就是有了预检、执行时的检查也不能删的原因。
     */
    @Test
    void modifiedArgsAreCheckedAgainAtExecution(@TempDir Path tempDir) throws Exception {
        Path projectRoot = Files.createDirectories(tempDir.resolve("project"));
        Path outside = tempDir.resolve("outside.txt");
        String modifiedArgs = "{\"path\":\"" + outside.toString().replace("\\", "\\\\") + "\",\"content\":\"x\"}";
        StubHandler stub = new StubHandler(req -> ApprovalResult.modify(modifiedArgs));
        HitlToolRegistry registry = new HitlToolRegistry(stub);
        registry.setProjectPath(projectRoot.toString());

        String result = registry.executeTool("write_file", "{\"path\":\"inside.txt\",\"content\":\"x\"}");

        assertEquals(1, stub.requestCount(), "原参数在项目内，应正常弹审批");
        assertTrue(result.startsWith("🛡️ 策略拒绝"), "改过的参数越界，执行时应被拒: " + result);
        assertFalse(Files.exists(outside));
    }

    /** 可预设决策结果的 HitlHandler stub。 */
    private static final class StubHandler implements HitlHandler {
        private final Function<ApprovalRequest, ApprovalResult> decision;
        private final List<ApprovalRequest> received = new ArrayList<>();
        private final List<String> approvedServers = new ArrayList<>();
        private boolean enabled = true;

        StubHandler(Function<ApprovalRequest, ApprovalResult> decision) {
            this.decision = decision;
        }

        @Override
        public ApprovalResult requestApproval(ApprovalRequest request) {
            received.add(request);
            return decision.apply(request);
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        int requestCount() {
            return received.size();
        }

        void approveServer(String serverName) {
            approvedServers.add(serverName);
        }

        @Override
        public boolean isApprovedAllByServer(String serverName) {
            return approvedServers.contains(serverName);
        }
    }

    private static void registerMcpTool(HitlToolRegistry registry, String serverName, String toolName,
                                        Function<String, String> invoker) {
        registry.registerMcpTool(new McpToolDescriptor(
                serverName,
                toolName,
                McpToolDescriptor.namespaced(serverName, toolName),
                "test tool",
                JsonNodeFactory.instance.objectNode()
        ), invoker);
    }
}

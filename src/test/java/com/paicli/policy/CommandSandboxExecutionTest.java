package com.paicli.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paicli.hitl.ApprovalPolicy;
import com.paicli.hitl.ApprovalRequest;
import com.paicli.hitl.ApprovalResult;
import com.paicli.hitl.HitlHandler;
import com.paicli.hitl.HitlToolRegistry;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 在真实的沙箱（macOS 的 sandbox-exec、Linux 的 bwrap）里跑命令，验证沙箱确实拦住了、该放行的放行了，
 * 以及申请沙箱外执行的审批流程。Linux 特有的部分在 {@link CommandSandboxLinuxExecutionTest}。
 *
 * <p>沙箱的临时目录特意只给一个子目录：macOS 上真实的临时目录整块可写，JUnit 的 @TempDir 又在它下面，
 * 那样测不出「写到沙箱外」。Linux 上沙箱里的 /tmp 是私有的，宿主机 /tmp 下面的东西沙箱里根本看不到，
 * 所以测试目录改放 /var/tmp。</p>
 */
class CommandSandboxExecutionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final boolean LINUX = CommandSandbox.Backend.current() == CommandSandbox.Backend.BUBBLEWRAP;

    @TempDir
    Path tempDir;

    private Path base;
    private Path project;
    private Path home;
    private Path outside;
    private CommandSandbox sandbox;
    private String previousAuditDir;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(CommandSandbox.platformUnavailableReason() == null,
                "需要能用的系统沙箱：" + CommandSandbox.platformUnavailableReason());
        base = LINUX ? Files.createTempDirectory(Path.of("/var/tmp"), "paicli-sandbox-test-") : tempDir;
        previousAuditDir = System.getProperty("paicli.audit.dir");
        System.setProperty("paicli.audit.dir", base.resolve("audit").toString());
        project = Files.createDirectories(base.resolve("project"));
        home = Files.createDirectories(base.resolve("home"));
        outside = Files.createDirectories(base.resolve("outside"));
        Path scratch = Files.createDirectories(base.resolve("tmp"));
        sandbox = CommandSandbox.of(new CommandSandbox.Settings(true, false, List.of(), Set.of()), home, List.of(scratch), null);
    }

    @AfterEach
    void restoreAuditDir() {
        if (previousAuditDir == null) {
            System.clearProperty("paicli.audit.dir");
        } else {
            System.setProperty("paicli.audit.dir", previousAuditDir);
        }
        if (LINUX && base != null) {
            LinuxBubblewrap.State.deleteTree(base);
        }
    }

    /** 沙箱拦下读写时的报错：macOS 一律 Operation not permitted；Linux 写报 Read-only file system，读凭据报 Permission denied。 */
    private static void assertBlocked(String result) {
        assertTrue(LINUX
                ? result.contains("Read-only file system") || result.contains("Permission denied")
                : result.contains("Operation not permitted"), result);
    }

    private <T extends ToolRegistry> T configure(T registry) {
        registry.setProjectPath(project.toString());
        registry.setCommandSandbox(sandbox);
        return registry;
    }

    private static String command(String command) {
        return MAPPER.createObjectNode().put("command", command).toString();
    }

    private static String escalated(String command, String reason) {
        ObjectNode node = MAPPER.createObjectNode().put("command", command).put("escalate", true);
        return node.put("reason", reason).toString();
    }

    @Test
    void writesInsideProjectButNotOutsideAndExplainsWhy() {
        Path target = outside.resolve("x.txt");

        String result = configure(new ToolRegistry()).executeTool("execute_command",
                command("echo hi > inside.txt; echo hi > '" + target + "'"));

        assertTrue(Files.exists(project.resolve("inside.txt")), result);
        assertFalse(Files.exists(target), "项目目录之外不能写：" + result);
        assertBlocked(result);
        assertTrue(result.contains("[沙箱]") && result.contains("escalate=true"), "要告诉模型是沙箱拦的、可以怎么申请：" + result);
    }

    /** git 钩子会在你下次（沙箱外）跑 git 时执行；.env 里放着 Key。 */
    @Test
    void gitHooksAreNotWritableAndProjectEnvIsUnreadable() throws Exception {
        Files.createDirectories(project.resolve(".git/hooks"));
        Files.writeString(project.resolve(".env"), "GLM_API_KEY=sk-should-not-leak\n");

        String result = configure(new ToolRegistry()).executeTool("execute_command",
                command("echo evil > .git/hooks/pre-commit; cat .env; ls -a"));

        assertFalse(Files.exists(project.resolve(".git/hooks/pre-commit")), result);
        assertFalse(result.contains("sk-should-not-leak"), result);
        assertTrue(result.contains(".env"), "只禁读内容，文件名照样看得到，遍历目录的工具不会因此报错：" + result);
    }

    @Test
    void credentialsInHomeAreUnreadable() throws Exception {
        Path key = Files.createDirectories(home.resolve(".ssh")).resolve("id_ed25519");
        Files.writeString(key, "PRIVATE KEY MATERIAL");

        String result = configure(new ToolRegistry()).executeTool("execute_command", command("cat '" + key + "'"));

        assertFalse(result.contains("PRIVATE KEY MATERIAL"), result);
        assertBlocked(result);
    }

    /** 本机常开着代理，放行本机端口就等于放行外网，所以本机端口也要拦。 */
    @Test
    void networkIsBlockedIncludingLoopback() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String result = configure(new ToolRegistry()).executeTool("execute_command",
                    command("exec 3<>/dev/tcp/127.0.0.1/" + server.getLocalPort() + " && echo CONNECTED"));

            assertFalse(result.contains("CONNECTED"), result);
            assertTrue(result.contains("禁止联网"), result);
        }
    }

    @Test
    void sandboxedJvmsAreToldToRunHeadless() {
        String result = configure(new ToolRegistry()).executeTool("execute_command", command("echo \"$JAVA_TOOL_OPTIONS\""));

        assertTrue(result.contains("-Djava.awt.headless=true"), result);
    }

    /** 微信、Runtime API 没有审批面：申请越界一律拒绝，而且命令根本不执行。 */
    @Test
    void escalationWithoutAnApprovalSurfaceIsRefusedAndNotRun() {
        Path target = outside.resolve("escaped.txt");

        String result = configure(new ToolRegistry()).executeTool("execute_command",
                escalated("touch '" + target + "'", "要写项目外的文件"));

        assertTrue(result.startsWith("🛡️ 策略拒绝"), result);
        assertFalse(Files.exists(target));
    }

    /** HITL 默认关闭；要是越界申请也跟着自动通过，模型带一句 escalate=true 就绕开了沙箱。 */
    @Test
    void escalationAsksEvenWhenHitlIsOffAndRunsOutsideOnceApproved() {
        StubHandler handler = new StubHandler(request -> ApprovalResult.approve());
        Path target = outside.resolve("escaped.txt");

        String result = configure(new HitlToolRegistry(handler)).executeTool("execute_command",
                escalated("touch '" + target + "' && echo done", "需要在项目外生成文件"));

        assertEquals(1, handler.received.size());
        ApprovalRequest request = handler.received.get(0);
        assertEquals(ApprovalPolicy.UNSANDBOXED_COMMAND, request.toolName());
        assertEquals("需要在项目外生成文件", request.suggestion(), "审批框要把模型给的理由展示给人");
        assertTrue(request.mustAskEvenIfHitlDisabled());
        assertTrue(Files.exists(target), result);
        assertTrue(result.contains("沙箱外执行"), result);
    }

    @Test
    void rejectedEscalationDoesNotRun() {
        StubHandler handler = new StubHandler(request -> ApprovalResult.reject("不需要联网"));
        Path target = outside.resolve("escaped.txt");

        String result = configure(new HitlToolRegistry(handler)).executeTool("execute_command",
                escalated("touch '" + target + "'", "试试"));

        assertTrue(result.startsWith("[HITL]"), result);
        assertFalse(Files.exists(target));
    }

    /** 对沙箱里的命令选过「全部放行」，不能顺带放行越界。 */
    @Test
    void approveAllForSandboxedCommandsDoesNotCoverEscalation() {
        StubHandler handler = new StubHandler(request -> ApprovalResult.reject("拒绝"));
        handler.approvedAll.add("execute_command");

        configure(new HitlToolRegistry(handler)).executeTool("execute_command",
                escalated("echo hi", "试试"));

        assertEquals(1, handler.received.size(), "越界申请必须单独问");
    }

    @Test
    void approveAllOnEscalationCoversLaterEscalationsInTheSession() {
        StubHandler handler = new StubHandler(request -> {
            throw new AssertionError("已经全部放行，不该再问");
        });
        handler.approvedAll.add(ApprovalPolicy.UNSANDBOXED_COMMAND);
        Path target = outside.resolve("escaped.txt");

        configure(new HitlToolRegistry(handler)).executeTool("execute_command",
                escalated("touch '" + target + "'", "批量生成"));

        assertTrue(Files.exists(target));
    }

    @Test
    void sandboxedCommandsDoNotPromptWhenHitlIsOff() {
        StubHandler handler = new StubHandler(request -> {
            throw new AssertionError("沙箱里的普通命令在 HITL 关闭时不该弹审批");
        });

        String result = configure(new HitlToolRegistry(handler)).executeTool("execute_command", command("echo ok"));

        assertTrue(result.contains("exit code: 0"), result);
    }

    private static final class StubHandler implements HitlHandler {
        private final Function<ApprovalRequest, ApprovalResult> decision;
        private final List<ApprovalRequest> received = new ArrayList<>();
        private final Set<String> approvedAll = new HashSet<>();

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
            return false;
        }

        @Override
        public void setEnabled(boolean enabled) {
        }

        @Override
        public boolean isApprovedAllByTool(String toolName) {
            return approvedAll.contains(toolName);
        }
    }
}

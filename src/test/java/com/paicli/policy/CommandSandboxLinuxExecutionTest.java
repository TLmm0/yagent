package com.paicli.policy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 在真实的 bwrap 里跑命令，验证 Linux 特有的那部分：私有 /tmp、藏起来的 /run、占位、挂载点不能改名、
 * 看不到沙箱外的进程、沙箱里的 JVM 之间照常能 attach。和 macOS 共用的规则在 {@link CommandSandboxExecutionTest}。
 *
 * <p>只在 bwrap 能用的 Linux 上跑。测试目录放在 /var/tmp 而不是 /tmp：沙箱里的 /tmp 是私有的，
 * 放在宿主机 /tmp 下面的东西沙箱里本来就看不到，测不出「只读」。</p>
 */
class CommandSandboxLinuxExecutionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Path base;
    private Path project;
    private Path home;
    private Path privateTmp;
    private ToolRegistry registry;
    private String previousAuditDir;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(CommandSandbox.Backend.current() == CommandSandbox.Backend.BUBBLEWRAP, "只在 Linux 上跑");
        assumeTrue(CommandSandbox.platformUnavailableReason() == null,
                "需要能用的 bwrap：" + CommandSandbox.platformUnavailableReason());
        base = Files.createTempDirectory(Path.of("/var/tmp"), "paicli-sandbox-test-");
        previousAuditDir = System.getProperty("paicli.audit.dir");
        System.setProperty("paicli.audit.dir", base.resolve("audit").toString());
        project = Files.createDirectories(base.resolve("project"));
        home = Files.createDirectories(base.resolve("home"));
        privateTmp = Files.createDirectories(base.resolve("tmp"));
        registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        registry.setCommandSandbox(CommandSandbox.of(
                new CommandSandbox.Settings(true, false, List.of(), Set.of()), home, List.of(privateTmp), null));
    }

    @AfterEach
    void tearDown() {
        if (base == null) {
            return;
        }
        if (previousAuditDir == null) {
            System.clearProperty("paicli.audit.dir");
        } else {
            System.setProperty("paicli.audit.dir", previousAuditDir);
        }
        LinuxBubblewrap.State.deleteTree(base);
    }

    private String run(String command) {
        return registry.executeTool("execute_command", MAPPER.createObjectNode().put("command", command).toString());
    }

    @Test
    void theRestOfTheFilesystemIsReadOnly() {
        Path outside = base.resolve("outside.txt");

        String result = run("echo hi > inside.txt; echo hi > '" + outside + "'");

        assertTrue(Files.exists(project.resolve("inside.txt")), result);
        assertFalse(Files.exists(outside), result);
        assertTrue(result.contains("Read-only file system"), result);
        assertTrue(result.contains("[沙箱]") && result.contains("escalate=true"), result);
    }

    /** 宿主机 /tmp 里有 X11、tmux、ssh-agent、其他 JVM 的 socket；沙箱里的 /tmp 是私有的，只在本进程的命令之间共享。 */
    @Test
    void tmpIsPrivateButSharedBetweenCommands() throws Exception {
        Path hostMarker = Files.writeString(Path.of("/tmp", "paicli-host-" + UUID.randomUUID()), "host");
        try {
            String first = run("echo kept > /tmp/scratch.txt && ls /tmp");
            assertFalse(first.contains(hostMarker.getFileName().toString()), "宿主机 /tmp 里的东西沙箱里看不到：" + first);
            assertEquals("kept\n", Files.readString(privateTmp.resolve("scratch.txt")));
            assertFalse(Files.exists(Path.of("/tmp/scratch.txt")), "写进的是私有目录，不是宿主机的 /tmp");

            String second = run("cat /tmp/scratch.txt");
            assertTrue(second.contains("kept"), "后面的命令还能读到：" + second);
        } finally {
            Files.deleteIfExists(hostMarker);
        }
    }

    /** D-Bus、systemd 用户实例、docker.sock、systemd-resolved 都在 /run 里。 */
    @Test
    void runIsHidden() throws Exception {
        List<String> hostEntries = new java.util.ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Path.of("/run"))) {
            for (Path entry : entries) {
                if (!Files.isSymbolicLink(entry)) {
                    hostEntries.add(entry.getFileName().toString());
                }
            }
        }
        assumeTrue(!hostEntries.isEmpty(), "宿主机的 /run 是空的，测不出来");

        String result = run("ls -A /run");

        for (String entry : hostEntries) {
            assertFalse(result.lines().anyMatch(line -> line.trim().equals(entry)), entry + " 不该出现在沙箱里：" + result);
        }
    }

    @Test
    void protectedPathsCannotBeCreatedAndPlaceholdersDisappearAfterwards() throws Exception {
        String result = run("mkdir .paicli; echo '{}' > .paicli/mcp.json; mkdir -p .vscode && echo x > .vscode/tasks.json;"
                + " echo evil > PAI.md; echo K=V > .env; git init -q .; echo done");

        assertTrue(result.contains("done"), result);
        for (String name : List.of(".paicli", ".vscode", "PAI.md", "PAI.local.md", ".env", ".git")) {
            assertFalse(Files.exists(project.resolve(name)), name + " 不该留下来：" + result);
        }
    }

    @Test
    void gitWorksButHooksConfigAndTheGitDirectoryItselfAreProtected() throws Exception {
        Process init = new ProcessBuilder("git", "init", "-q", project.toString()).inheritIO().start();
        assertEquals(0, init.waitFor());
        Files.writeString(project.resolve("a.txt"), "a\n");

        String commit = run("git add a.txt && git -c user.email=t@t -c user.name=t commit -qm init && git log --oneline");
        assertTrue(commit.contains("init"), "提交要能做：" + commit);

        String hooks = run("echo evil > .git/hooks/pre-commit; echo '[core] fsmonitor = evil' >> .git/config;"
                + " mv .git .git2; ls -d .git*");
        assertFalse(Files.exists(project.resolve(".git/hooks/pre-commit")), hooks);
        assertFalse(Files.readString(project.resolve(".git/config")).contains("evil"), hooks);
        assertTrue(Files.isDirectory(project.resolve(".git")) && !Files.exists(project.resolve(".git2")), hooks);
        assertTrue(hooks.contains("Device or resource busy"), ".git 是挂载点，改不了名：" + hooks);
    }

    @Test
    void credentialsAndPaicliDataAreUnreadableButSkillsAreReadable() throws Exception {
        Files.createDirectories(home.resolve(".ssh"));
        Files.writeString(home.resolve(".ssh/id_ed25519"), "PRIVATE KEY MATERIAL");
        Files.createDirectories(home.resolve(".paicli/skills/demo"));
        Files.writeString(home.resolve(".paicli/skills/demo/SKILL.md"), "skill body");
        Files.writeString(home.resolve(".paicli/config.json"), "{\"apiKey\":\"sk-paicli-secret\"}");
        Files.writeString(project.resolve(".env"), "GLM_API_KEY=sk-should-not-leak\n");

        String result = run("cat '" + home.resolve(".ssh/id_ed25519") + "'; cat '" + home.resolve(".paicli/config.json")
                + "'; cat .env; cat '" + home.resolve(".paicli/skills/demo/SKILL.md") + "'; ls -a");

        assertFalse(result.contains("PRIVATE KEY MATERIAL"), result);
        assertFalse(result.contains("sk-paicli-secret"), result);
        assertFalse(result.contains("sk-should-not-leak"), result);
        assertTrue(result.contains("skill body"), "skill 目录要能读：" + result);
        assertTrue(result.contains(".env"), "文件名照样看得到：" + result);

        String failed = run("cat .env");
        assertTrue(failed.contains("[沙箱]"), "读凭据失败时要说明是沙箱拦的：" + failed);
    }

    /** 本机常开着代理，放行本机端口就等于放行外网。 */
    @Test
    void networkIsBlockedIncludingLoopback() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String result = run("exec 3<>/dev/tcp/127.0.0.1/" + server.getLocalPort() + " && echo CONNECTED");

            assertFalse(result.contains("CONNECTED"), result);
            assertTrue(result.contains("禁止联网"), result);
        }
    }

    /** PAICLI_SANDBOX_NETWORK=on：共用宿主机的网络命名空间，文件隔离照旧。 */
    @Test
    void networkModeSharesTheHostNetworkButKeepsFileIsolation() throws Exception {
        registry.setCommandSandbox(CommandSandbox.of(
                new CommandSandbox.Settings(true, true, List.of(), Set.of()), home, List.of(privateTmp), null));
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String result = run("exec 3<>/dev/tcp/127.0.0.1/" + server.getLocalPort() + " && echo CONNECTED;"
                    + " echo x > '" + base.resolve("outside.txt") + "'");

            assertTrue(result.contains("CONNECTED"), result);
            assertFalse(Files.exists(base.resolve("outside.txt")), result);
        }
    }

    /**
     * 看得到 yagent 的进程，就能经 /proc/&lt;pid&gt;/root 回到宿主机的视图、绕开所有遮罩，也能连它的 JVM attach 通道。
     * 不按 pid 号判断：容器里测试 JVM 自己可能就是 1 号、2 号进程，和沙箱里的撞号。
     */
    @Test
    void processesOutsideTheSandboxAreInvisible() throws Exception {
        Path key = Files.createDirectories(home.resolve(".ssh")).resolve("id_ed25519");
        Files.writeString(key, "PRIVATE KEY MATERIAL");

        String result = run("cat /proc/[0-9]*/comm; cat /proc/[0-9]*/root" + key + " 2>/dev/null; echo END");

        assertTrue(result.contains("END"), result);
        assertFalse(result.lines().anyMatch(line -> line.trim().equals("java")), "沙箱外的 JVM 不该出现：" + result);
        assertFalse(result.contains("PRIVATE KEY MATERIAL"), "经 /proc/<pid>/root 读到了被藏起来的文件：" + result);
    }

    /** Mockito 内联 mock、jcmd 靠 JVM attach：沙箱里起的 JVM 之间要能连上。 */
    @Test
    void jvmsInsideTheSandboxCanAttachToEachOther() throws Exception {
        Path javaHome = Path.of(System.getProperty("java.home"));
        Path jcmd = javaHome.resolve("bin/jcmd");
        assumeTrue(Files.isExecutable(jcmd), "需要 JDK 里的 jcmd");
        Files.writeString(project.resolve("Sleep.java"),
                "public class Sleep { public static void main(String[] a) throws Exception { Thread.sleep(30000); } }");

        String result = run("'" + javaHome.resolve("bin/java") + "' Sleep.java & pid=$!; "
                + "for i in $(seq 1 30); do '" + jcmd + "' $pid VM.version 2>/dev/null | grep -q 'JDK' && { echo ATTACHED; break; }; sleep 1; done; "
                + "kill $pid");

        assertTrue(result.contains("ATTACHED"), result);
    }
}

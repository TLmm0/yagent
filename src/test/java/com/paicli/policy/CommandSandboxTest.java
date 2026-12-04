package com.paicli.policy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 命令沙箱里不起进程的那部分：环境变量过滤、macOS 的策略内容、失败说明、配置解析。
 * 一律按 macOS 构造，在 Linux 上跑也检查同一份 Seatbelt 策略；Linux 的 bwrap 参数在 {@link LinuxBubblewrapTest}。
 * 真正在沙箱里跑命令的验证在 {@link CommandSandboxExecutionTest}。
 */
class CommandSandboxTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void clearProperties() {
        System.clearProperty(CommandSandbox.PROP_ENABLED);
        System.clearProperty(CommandSandbox.PROP_NETWORK);
        System.clearProperty(CommandSandbox.PROP_WRITABLE);
        System.clearProperty(CommandSandbox.PROP_ENV_ALLOW);
    }

    private CommandSandbox sandbox(boolean network, Set<String> envAllow) throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home"));
        Path tmp = Files.createDirectories(tempDir.resolve("tmp"));
        return CommandSandbox.forMacOs(new CommandSandbox.Settings(true, network, List.of(), envAllow), home, List.of(tmp), null);
    }

    private static Map<String, String> environment() {
        Map<String, String> env = new HashMap<>();
        env.put("GLM_API_KEY", "k1");
        env.put("GITHUB_TOKEN", "k2");
        env.put("DB_PASSWORD", "k3");
        env.put("AWS_SECRET_ACCESS_KEY", "k4");
        env.put("PATH", "/usr/bin:/bin");
        env.put("HOME", "/Users/someone");
        env.put("SSH_AUTH_SOCK", "/tmp/agent.sock");
        return env;
    }

    /** 启动脚本把 .env 里的 Key 导出成了环境变量；不过滤的话，命令跑一句 env 就全看到了。 */
    @Test
    void secretLookingVariablesAreNotPassedToCommands() throws Exception {
        Map<String, String> env = environment();

        sandbox(false, Set.of()).prepareEnvironment(env, true);

        assertFalse(env.containsKey("GLM_API_KEY"));
        assertFalse(env.containsKey("GITHUB_TOKEN"));
        assertFalse(env.containsKey("DB_PASSWORD"));
        assertFalse(env.containsKey("AWS_SECRET_ACCESS_KEY"));
        assertEquals("/usr/bin:/bin", env.get("PATH"));
        assertTrue(env.containsKey("HOME"));
        assertTrue(env.containsKey("SSH_AUTH_SOCK"));
    }

    @Test
    void allowListKeepsNamedVariablesAndStarKeepsEverything() throws Exception {
        Map<String, String> named = environment();
        sandbox(false, Set.of("GITHUB_TOKEN")).prepareEnvironment(named, true);
        assertTrue(named.containsKey("GITHUB_TOKEN"));
        assertFalse(named.containsKey("GLM_API_KEY"));

        Map<String, String> all = environment();
        sandbox(false, Set.of("*")).prepareEnvironment(all, true);
        assertTrue(all.containsKey("GLM_API_KEY"));
    }

    /** 沙箱不放行窗口服务器，非 headless 的 JVM 一碰图形库就直接中止（实测退出码 134）。 */
    @Test
    void sandboxedJvmsRunHeadlessAndExistingOptionsAreKept() throws Exception {
        Map<String, String> fresh = new HashMap<>();
        sandbox(false, Set.of()).prepareEnvironment(fresh, true);
        assertEquals("-Djava.awt.headless=true", fresh.get("JAVA_TOOL_OPTIONS"));

        Map<String, String> existing = new HashMap<>(Map.of("JAVA_TOOL_OPTIONS", "-Xmx512m"));
        sandbox(false, Set.of()).prepareEnvironment(existing, true);
        assertEquals("-Xmx512m -Djava.awt.headless=true", existing.get("JAVA_TOOL_OPTIONS"));

        Map<String, String> outside = new HashMap<>();
        sandbox(false, Set.of()).prepareEnvironment(outside, false);
        assertFalse(outside.containsKey("JAVA_TOOL_OPTIONS"), "沙箱外执行不改 JVM 参数");
    }

    @Test
    void policyLimitsWritesProtectsAutoRunPathsAndHidesSecrets() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        CommandSandbox sandbox = sandbox(false, Set.of());

        CommandSandbox.Policy policy = sandbox.policyFor(project);
        String projectPath = CommandSandbox.canonical(project).toString();
        String homePath = CommandSandbox.canonical(tempDir.resolve("home")).toString();

        assertTrue(policy.text().contains("(deny default)"), "基础策略是默认全部禁止");
        assertTrue(policy.params().containsValue(projectPath), "项目目录可写");
        assertTrue(policy.params().containsValue(projectPath + "/.git/hooks"));
        assertTrue(policy.params().containsValue(projectPath + "/.git/config"));
        assertTrue(policy.params().containsValue(projectPath + "/.paicli"));
        assertTrue(policy.params().containsValue(projectPath + "/.git"), ".git 不能改名，否则改名后写 hooks 再改回来就绕过了");
        assertTrue(policy.params().containsValue(homePath + "/.ssh"));
        assertTrue(policy.params().containsValue(projectPath + "/.env"));
        assertTrue(policy.params().containsValue(homePath + "/.paicli/skills"), "skill 目录要能读");
        assertFalse(policy.text().contains("(allow network-outbound (remote ip))"), "默认断网");
        assertTrue(policy.params().values().stream().anyMatch(value -> value.endsWith(".java_pid" + ProcessHandle.current().pid())),
                "yagent 自己的 JVM attach socket 必须禁掉，连上就能往这个进程里加载代码");
        assertTrue(policy.text().contains("(deny mach-lookup (xpc-service-name-prefix \"\"))"));
    }

    @Test
    void networkCanBeAllowedButUnixSocketsStayRestricted() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));

        String text = sandbox(true, Set.of()).policyFor(project).text();

        assertTrue(text.contains("(allow network-outbound (remote ip))"));
        assertFalse(text.contains("(allow network-outbound (remote unix-socket))"),
                "临时目录里有 Chrome 等程序的 socket，联网模式也不能放开全部 unix socket");
    }

    /** /tmp 的上级就是 /：只有 macOS 的 /private/var/folders/xx/yyyy/T 才往上放一级。 */
    @Test
    void tempRootsNeverWidenToTheFilesystemRoot() {
        List<Path> fromTmp = CommandSandbox.defaultTempRoots(Path.of("/tmp"));
        assertFalse(fromTmp.contains(Path.of("/")));

        List<Path> fromDarwin = CommandSandbox.defaultTempRoots(Path.of("/private/var/folders/ab/cdef/T"));
        assertTrue(fromDarwin.contains(Path.of("/private/var/folders/ab/cdef")), fromDarwin.toString());
    }

    @Test
    void filesystemRootIsNeverAcceptedAsExtraWritableRoot() throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home"));
        Path project = Files.createDirectories(tempDir.resolve("project"));
        CommandSandbox sandbox = CommandSandbox.of(
                new CommandSandbox.Settings(true, false, List.of(Path.of("/")), Set.of()), home, List.of(), null);

        assertFalse(sandbox.writableRoots(project).contains(Path.of("/")));
    }

    @Test
    void settingsAreReadFromSystemProperties() {
        Path home = tempDir.resolve("home");
        System.setProperty(CommandSandbox.PROP_ENABLED, "off");
        System.setProperty(CommandSandbox.PROP_NETWORK, "on");
        System.setProperty(CommandSandbox.PROP_WRITABLE, "~/.m2/repository, /opt/cache");
        System.setProperty(CommandSandbox.PROP_ENV_ALLOW, "GH_TOKEN,NPM_TOKEN");

        CommandSandbox.Settings settings = CommandSandbox.Settings.fromSystem(home);

        assertFalse(settings.enabled());
        assertTrue(settings.networkAllowed());
        assertEquals(List.of(home.resolve(".m2/repository"), Path.of("/opt/cache")), settings.extraWritable());
        assertEquals(Set.of("GH_TOKEN", "NPM_TOKEN"), settings.envAllow());
    }

    @Test
    void escalationIsOnlyRecognisedWhenExplicitlyTrue() {
        assertTrue(CommandSandbox.requestsEscalation("{\"command\":\"ls\",\"escalate\":true,\"reason\":\"要联网\"}"));
        assertTrue(CommandSandbox.requestsEscalation("{\"command\":\"ls\",\"escalate\":\"true\"}"));
        assertFalse(CommandSandbox.requestsEscalation("{\"command\":\"ls\"}"));
        assertFalse(CommandSandbox.requestsEscalation("{\"command\":\"ls\",\"escalate\":false}"));
        assertFalse(CommandSandbox.requestsEscalation("not json"));
        assertTrue(CommandSandbox.requestsEscalation(Map.of("command", "ls", "escalate", "true")));
        assertEquals("要联网", CommandSandbox.escalationReason("{\"escalate\":true,\"reason\":\" 要联网 \"}"));
        assertNull(CommandSandbox.escalationReason("{\"escalate\":true}"));
    }

    /** Cursor 实测：不说清楚是哪条限制拦的，模型会原样重试同一条命令。 */
    @Test
    void failureHintNamesTheConstraintThatBlockedTheCommand() throws Exception {
        CommandSandbox sandbox = sandbox(false, Set.of());

        String network = sandbox.failureHint("bash: connect: Operation not permitted\nbash: /dev/tcp/127.0.0.1/8080: Operation not permitted");
        assertTrue(network.contains("禁止联网"), network);
        assertFalse(network.contains("只允许写"), "联网被拦报的 Operation not permitted 不能算成写文件被拦：" + network);

        String file = sandbox.failureHint("bash: /Users/x/.zshrc: Operation not permitted");
        assertTrue(file.contains("只允许写项目目录和临时目录"), file);
        assertTrue(file.contains("escalate=true"), file);

        assertNull(sandbox.failureHint("error: cannot find symbol\nBUILD FAILURE"), "和沙箱无关的失败不加说明");
    }

    @Test
    void networkFailuresAreNotBlamedOnTheSandboxWhenNetworkIsAllowed() throws Exception {
        assertNull(sandbox(true, Set.of()).failureHint("curl: (6) Could not resolve host: example.invalid"));
    }

    @Test
    void inactiveSandboxSaysSoInTheToolDescription() throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home"));
        CommandSandbox unavailable = CommandSandbox.of(
                new CommandSandbox.Settings(true, false, List.of(), Set.of()), home, List.of(), "命令沙箱目前只支持 macOS");
        CommandSandbox disabled = CommandSandbox.of(
                new CommandSandbox.Settings(false, false, List.of(), Set.of()), home, List.of(), null);

        assertFalse(unavailable.active());
        assertTrue(unavailable.toolDescription().contains("没有沙箱隔离"));
        assertTrue(unavailable.toolDescription().contains("只支持 macOS"));
        assertTrue(disabled.toolDescription().contains("用户关闭了沙箱"));
        assertNull(unavailable.failureHint("Operation not permitted"), "没开沙箱时不能把失败算到沙箱头上");
        assertEquals(List.of("bash", "-c", "ls"), unavailable.launch("ls", tempDir, true).argv());

        assertTrue(sandbox(false, Set.of()).toolDescription().contains("不能联网"));
        assertTrue(sandbox(true, Set.of()).toolDescription().contains("可以联网"));
    }
}

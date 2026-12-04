package com.paicli.policy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Linux 沙箱拼出来的 bwrap 参数和占位的生命周期。不启动 bwrap，任何系统上都能跑；
 * 真正在 bwrap 里执行命令的验证在 {@link CommandSandboxLinuxExecutionTest}。
 */
class LinuxBubblewrapTest {

    private static final Path FAKE_BWRAP = Path.of("/usr/bin/bwrap");

    @TempDir
    Path tempDir;

    private Path home;
    private Path project;
    private Path privateTmp;

    @BeforeEach
    void setUp() throws Exception {
        home = Files.createDirectories(tempDir.resolve("home"));
        project = Files.createDirectories(tempDir.resolve("project"));
        privateTmp = Files.createDirectories(tempDir.resolve("tmp"));
    }

    private CommandSandbox sandbox(boolean network) {
        return CommandSandbox.forLinux(new CommandSandbox.Settings(true, network, List.of(), Set.of()),
                home, () -> privateTmp, FAKE_BWRAP, null);
    }

    private static String p(Path path) {
        return CommandSandbox.canonical(path).toString();
    }

    private static int indexOf(List<String> argv, String... sequence) {
        return Collections.indexOfSubList(argv, List.of(sequence));
    }

    private static void assertSequence(List<String> argv, String... sequence) {
        assertTrue(indexOf(argv, sequence) >= 0, "缺少 " + String.join(" ", sequence) + "：\n" + String.join(" ", argv));
    }

    private List<String> projectEntries() throws Exception {
        try (Stream<Path> entries = Files.list(project)) {
            return entries.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void namespacesAreIsolatedAndOnlyTheProjectIsWritable() throws Exception {
        try (CommandSandbox.Launch launch = sandbox(false).launch("echo hi", project, true)) {
            List<String> argv = launch.argv();

            assertEquals(FAKE_BWRAP.toString(), argv.get(0));
            for (String flag : List.of("--new-session", "--die-with-parent", "--unshare-user", "--unshare-pid",
                    "--unshare-ipc", "--unshare-net")) {
                assertTrue(argv.contains(flag), flag);
            }
            assertSequence(argv, "--ro-bind", "/", "/");
            assertSequence(argv, "--proc", "/proc");
            assertSequence(argv, "--bind", p(privateTmp), "/tmp");
            assertSequence(argv, "--bind", p(project), p(project));
            assertSequence(argv, "--chdir", p(project));
            assertSequence(argv, "--cap-drop", "ALL", "--", "bash", "-c", "echo hi");
            assertTrue(indexOf(argv, "--ro-bind", "/", "/") < indexOf(argv, "--bind", p(project), p(project)),
                    "可写目录要挂在只读的根之后，否则会被盖住");
        }
    }

    @Test
    void networkModeKeepsTheHostNetworkNamespace() throws Exception {
        try (CommandSandbox.Launch launch = sandbox(true).launch("true", project, true)) {
            assertFalse(launch.argv().contains("--unshare-net"));
            assertTrue(launch.argv().contains("--unshare-pid"), "联网也不能看到沙箱外的进程");
        }
    }

    @Test
    void unsandboxedCommandsAreNotWrapped() throws Exception {
        try (CommandSandbox.Launch launch = sandbox(false).launch("ls", project, false)) {
            assertEquals(List.of("bash", "-c", "ls"), launch.argv());
        }
    }

    /** .git 本身钉住（挂载点不能改名），否则「改名、写 hooks、再改回来」就绕过了只读的 hooks。 */
    @Test
    void existingProtectedPathsAreReadOnlyAndTheirParentsArePinned() throws Exception {
        Files.createDirectories(project.resolve(".git/hooks"));
        Files.writeString(project.resolve(".git/config"), "[core]\n");

        try (CommandSandbox.Launch launch = sandbox(false).launch("true", project, true)) {
            List<String> argv = launch.argv();
            int projectBind = indexOf(argv, "--bind", p(project), p(project));
            int pin = indexOf(argv, "--bind", p(project.resolve(".git")), p(project.resolve(".git")));
            int hooks = indexOf(argv, "--ro-bind", p(project.resolve(".git/hooks")), p(project.resolve(".git/hooks")));
            int config = indexOf(argv, "--ro-bind", p(project.resolve(".git/config")), p(project.resolve(".git/config")));

            assertTrue(projectBind >= 0 && pin > projectBind, String.join(" ", argv));
            assertTrue(hooks > pin && config > pin, "钉住 .git 的那次挂载会盖住先挂的只读 hooks，必须在前面");
        }
    }

    /** 不存在的受保护路径不占住的话，沙箱里能新建 .paicli/mcp.json，yagent 下次启动就会执行里面的命令。 */
    @Test
    void missingProtectedPathsGetPlaceholdersThatAreRemovedAfterTheCommand() throws Exception {
        CommandSandbox.Launch launch = sandbox(false).launch("true", project, true);
        try {
            assertTrue(Files.isDirectory(project.resolve(".paicli")));
            assertTrue(Files.isDirectory(project.resolve(".vscode")));
            assertTrue(Files.isRegularFile(project.resolve("PAI.md")));
            assertTrue(Files.isRegularFile(project.resolve("PAI.local.md")));
            assertTrue(Files.isRegularFile(project.resolve(".env")));
            assertTrue(Files.isDirectory(project.resolve(".git")),
                    "还不是 git 仓库：整个 .git 占住，git init 建不出 hooks；必须是目录，空的 .git 文件会让上层仓库的 git 报错");
            assertFalse(Files.exists(project.resolve(".git/hooks")), "占位里不能再放东西，否则它就不空、删不掉了");
            for (String name : List.of(".paicli", ".vscode", "PAI.md", ".git")) {
                assertSequence(launch.argv(), "--ro-bind", p(project.resolve(name)), p(project.resolve(name)));
            }
        } finally {
            launch.close();
        }

        assertEquals(List.of(), projectEntries(), "命令结束后占位全部删掉");
    }

    @Test
    void placeholdersStayWhileAnotherCommandStillUsesThem() throws Exception {
        CommandSandbox sandbox = sandbox(false);
        CommandSandbox.Launch first = sandbox.launch("true", project, true);
        CommandSandbox.Launch second = sandbox.launch("true", project, true);
        assertSequence(second.argv(), "--ro-bind", p(project.resolve("PAI.md")), p(project.resolve("PAI.md")));
        assertSequence(second.argv(), "--ro-bind", p(project.resolve(".git")), p(project.resolve(".git")));
        assertFalse(second.argv().contains("--bind") && Collections.indexOfSubList(second.argv(),
                        List.of("--bind", p(project.resolve(".git")), p(project.resolve(".git")))) >= 0,
                "别人的 .git 占位不能当成真目录钉成可写");
        assertFalse(Files.exists(project.resolve(".git/hooks")), "不能往别人的占位里再建 hooks，否则它就删不掉了");

        first.close();
        assertTrue(Files.exists(project.resolve("PAI.md")),
                "第二条命令还在跑：这时删掉挂载点，它沙箱里的只读挂载会被内核一起卸掉");

        second.close();
        assertEquals(List.of(), projectEntries());
    }

    @Test
    void contentWrittenIntoAPlaceholderFromOutsideIsKept() throws Exception {
        CommandSandbox.Launch launch = sandbox(false).launch("true", project, true);
        Files.writeString(project.resolve("PAI.md"), "用户在宿主机上刚写的");
        launch.close();

        assertEquals("用户在宿主机上刚写的", Files.readString(project.resolve("PAI.md")));
    }

    @Test
    void preExistingEmptyFilesAreNeverTreatedAsPlaceholders() throws Exception {
        Files.createFile(project.resolve("PAI.md"));
        Files.createDirectory(project.resolve(".vscode"));

        sandbox(false).launch("true", project, true).close();

        assertTrue(Files.exists(project.resolve("PAI.md")));
        assertTrue(Files.isDirectory(project.resolve(".vscode")));
    }

    /** yagent 被强杀时占位没人交还；下次碰到时认出是死进程留下的，用完照样清掉。 */
    @Test
    void placeholdersLeftByAKilledProcessAreCleanedUpNextTime() throws Exception {
        Process gone = new ProcessBuilder("true").start();
        gone.waitFor();
        Path pai = CommandSandbox.canonical(project).resolve("PAI.md");
        new SandboxPlaceholders(home.resolve(".paicli/sandbox/placeholders"), gone.pid())
                .acquire(pai, SandboxPlaceholders.Kind.FILE);
        assertTrue(Files.exists(pai));

        sandbox(false).launch("true", project, true).close();

        assertEquals(List.of(), projectEntries());
    }

    @Test
    void credentialsAreMaskedAndPaicliHomeOnlyShowsSkills() throws Exception {
        Files.createDirectories(home.resolve(".ssh"));
        Files.writeString(home.resolve(".ssh/id_ed25519"), "PRIVATE KEY");
        Files.writeString(home.resolve(".netrc"), "machine example.com password secret");
        Files.createDirectories(home.resolve(".docker/desktop"));
        Files.createDirectories(home.resolve(".paicli/skills/demo"));
        Files.writeString(home.resolve(".paicli/config.json"), "{}");
        Files.writeString(project.resolve(".env"), "GLM_API_KEY=sk-test");

        try (CommandSandbox.Launch launch = sandbox(false).launch("true", project, true)) {
            List<String> argv = launch.argv();
            String maskDir = LinuxBubblewrap.State.maskDir().toString();
            String maskFile = LinuxBubblewrap.State.maskFile().toString();

            assertSequence(argv, "--ro-bind", maskDir, p(home.resolve(".ssh")));
            assertSequence(argv, "--ro-bind", maskFile, p(home.resolve(".netrc")));
            assertSequence(argv, "--ro-bind", maskDir, p(home.resolve(".docker")));
            assertSequence(argv, "--tmpfs", p(home.resolve(".paicli")));
            assertSequence(argv, "--ro-bind", p(home.resolve(".paicli/skills")), p(home.resolve(".paicli/skills")));
            assertSequence(argv, "--remount-ro", p(home.resolve(".paicli")));
            assertFalse(argv.contains(p(home.resolve(".paicli/config.json"))));

            int projectEnv = indexOf(argv, "--ro-bind", maskFile, p(project.resolve(".env")));
            assertTrue(projectEnv > indexOf(argv, "--bind", p(project), p(project)),
                    "项目里的 .env 要在项目挂上来之后再盖，否则被项目的挂载盖回去");
        }
    }

    /** 在 skill 目录里开发 skill：项目落在被藏起来的 ~/.paicli 下面，要先藏、再把项目挂回来。 */
    @Test
    void aProjectInsideAHiddenDirectoryStaysWritable() throws Exception {
        Path skillProject = Files.createDirectories(home.resolve(".paicli/skills/my-skill"));

        try (CommandSandbox.Launch launch = sandbox(false).launch("true", skillProject, true)) {
            List<String> argv = launch.argv();
            int hide = indexOf(argv, "--tmpfs", p(home.resolve(".paicli")));
            int mountPoint = indexOf(argv, "--dir", p(skillProject));
            int remount = indexOf(argv, "--remount-ro", p(home.resolve(".paicli")));
            int bind = indexOf(argv, "--bind", p(skillProject), p(skillProject));

            assertTrue(hide >= 0 && hide < mountPoint && mountPoint < remount && remount < bind, String.join(" ", argv));
        }
    }

    /** 在 ~ 下启动：启动脚本要保护，但空占位本身会改变行为的那几个不放。 */
    @Test
    void homeAsProjectProtectsStartupFilesWithoutHarmfulPlaceholders() throws Exception {
        Files.writeString(home.resolve(".zshrc"), "export A=1\n");
        Files.createDirectories(home.resolve(".m2"));

        CommandSandbox.Launch launch = sandbox(false).launch("true", home, true);
        try {
            assertSequence(launch.argv(), "--ro-bind", p(home.resolve(".zshrc")), p(home.resolve(".zshrc")));
            assertTrue(Files.isRegularFile(home.resolve(".zshenv")), "空的 .zshenv 什么都不做，可以占位");
            assertFalse(Files.exists(home.resolve(".bash_profile")), "空的 .bash_profile 会让 bash 登录时不再读 .profile");
            assertFalse(Files.exists(home.resolve(".m2/settings.xml")), "Maven 读到空的 settings.xml 直接报错");
            assertFalse(Files.exists(home.resolve(".gradle")), "上级目录不存在时不能占住整个 ~/.gradle");
        } finally {
            launch.close();
        }
        assertFalse(Files.exists(home.resolve(".zshenv")));
    }

    @Test
    void wslIsRecognised() {
        assertTrue(LinuxBubblewrap.isWsl("5.15.167.4-microsoft-standard-WSL2", null));
        assertTrue(LinuxBubblewrap.isWsl(null, "Ubuntu-24.04"));
        assertFalse(LinuxBubblewrap.isWsl("6.8.0-45-generic", null));
        assertFalse(LinuxBubblewrap.isWsl(null, ""));
    }

    /** Linux 上被拦的报错和 macOS 不一样：只读、挂载点占用、凭据 Permission denied、断网后 connection refused。 */
    @Test
    void failureHintsUnderstandLinuxErrors() {
        CommandSandbox sandbox = sandbox(false);

        String readOnly = sandbox.failureHint("touch: cannot touch '/home/u/.zshrc': Read-only file system");
        assertNotNull(readOnly);
        assertTrue(readOnly.contains("只允许写项目目录"), readOnly);
        assertNotNull(sandbox.failureHint("mv: cannot move '.git' to '.git2': Device or resource busy"));
        assertNotNull(sandbox.failureHint("cat: /home/u/.ssh/id_rsa: Permission denied"));
        assertNotNull(sandbox.failureHint("cat: .env: Permission denied"));
        assertNull(sandbox.failureHint("bash: ./build.sh: Permission denied"), "和沙箱无关的 Permission denied 不能算到沙箱头上");

        String network = sandbox.failureHint("curl: (7) Failed to connect to localhost port 8080 after 0 ms: Connection refused");
        assertNotNull(network);
        assertTrue(network.contains("禁止联网"), network);
        assertNull(sandbox(true).failureHint("curl: (7) Failed to connect to localhost port 8080: Connection refused"),
                "允许联网时连不上是对面的事");
    }

    @Test
    void toolDescriptionSaysTmpIsPrivate() {
        String description = sandbox(false).toolDescription();
        assertTrue(description.contains("/tmp 是私有的"), description);
        assertTrue(description.contains("不能联网"), description);
        assertTrue(sandbox(false).statusLines(project).get(0).contains("Linux bubblewrap"));
    }
}

package com.paicli.prompt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class EnvironmentInfoTest {

    @Test
    void describesOperatingSystemShellProjectRootAndModel(@TempDir Path dir) {
        String text = EnvironmentInfo.describe(dir, "glm / glm-5.3");

        assertTrue(text.contains("- 操作系统: "), text);
        assertTrue(text.contains("- execute_command 用 bash 执行"), text);
        assertTrue(text.contains("- 项目根目录: " + dir.toAbsolutePath().normalize()), text);
        assertTrue(text.contains("- 当前模型: glm / glm-5.3"), text);
    }

    @Test
    void macOsIsNamedAndWarnsAboutBsdTools() {
        String original = System.getProperty("os.name");
        try {
            System.setProperty("os.name", "Mac OS X");
            assertTrue(EnvironmentInfo.operatingSystem().startsWith("macOS"));
            assertTrue(EnvironmentInfo.operatingSystem().contains("sed -i ''"));
        } finally {
            System.setProperty("os.name", original);
        }
    }

    @Test
    void nonRepositoryIsReportedAsSuch(@TempDir Path dir) {
        assumeTrue(gitAvailable(), "本机没有 git");

        assertTrue(EnvironmentInfo.gitSnapshot(dir).startsWith("不是 git 仓库"));
    }

    @Test
    void reportsBranchAndUncommittedChanges(@TempDir Path dir) throws Exception {
        assumeTrue(gitAvailable(), "本机没有 git");
        git(dir, "init", "-q", "-b", "trunk");
        Files.writeString(dir.resolve("a.txt"), "a");
        Files.writeString(dir.resolve("b.txt"), "b");

        String snapshot = EnvironmentInfo.gitSnapshot(dir);

        assertTrue(snapshot.startsWith("分支 trunk，2 个未跟踪的文件或目录"), snapshot);

        git(dir, "add", "a.txt");
        git(dir, "-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", "init");
        Files.writeString(dir.resolve("a.txt"), "changed");
        String afterCommit = EnvironmentInfo.gitSnapshot(dir);
        assertTrue(afterCommit.startsWith("分支 trunk，1 个已跟踪文件有未提交的改动，1 个未跟踪的文件或目录"), afterCommit);
        assertTrue(snapshot.contains("快照"), snapshot);
    }

    /**
     * system prompt 每次 run 都重建，排在提示词前缀最前面：git 状态要是每轮重取，
     * Agent 改一个文件，下一轮整段对话的提示词缓存就全部失效。所以只在第一次取。
     */
    @Test
    void gitStateIsASnapshotThatDoesNotChangeTheSystemPromptLater(@TempDir Path dir) throws Exception {
        assumeTrue(gitAvailable(), "本机没有 git");
        git(dir, "init", "-q", "-b", "main");

        String first = EnvironmentInfo.describe(dir, "m");
        Files.writeString(dir.resolve("changed.txt"), "x");
        String second = EnvironmentInfo.describe(dir, "m");

        assertEquals(first, second);
        assertTrue(first.contains("工作区干净"), first);
    }

    private static boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = dir.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0, String.join(" ", command));
    }
}

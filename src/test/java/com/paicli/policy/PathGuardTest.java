package com.paicli.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PathGuardTest {

    /**
     * 项目根内的相对路径放行。
     */
    @Test
    void allowsRelativePathInsideRoot(@TempDir Path root) throws Exception {
        PathGuard guard = new PathGuard(root.toString());
        Path resolved = guard.resolveSafe("src/Main.java");
        assertTrue(resolved.startsWith(root.toRealPath()));
        assertTrue(resolved.endsWith(Path.of("src", "Main.java")));
    }

    /**
     * 项目根内的绝对路径放行。
     */
    @Test
    void allowsAbsolutePathInsideRoot(@TempDir Path root) throws Exception {
        PathGuard guard = new PathGuard(root.toString());
        Path target = root.resolve("a/b.txt");
        Path resolved = guard.resolveSafe(target.toString());
        assertTrue(resolved.startsWith(root.toRealPath()));
    }

    /**
     * 当前目录放行。
     */
    @Test
    void allowsCurrentDirectory(@TempDir Path root) throws Exception {
        PathGuard guard = new PathGuard(root.toString());
        Path resolved = guard.resolveSafe(".");
        assertEquals(root.toRealPath(), resolved);
    }

    /**
     * 目标尚不存在也放行（新建文件的正常情况）。
     */
    @Test
    void allowsNonExistingTargetForCreate(@TempDir Path root) throws Exception {
        PathGuard guard = new PathGuard(root.toString());
        Path resolved = guard.resolveSafe("nested/deeply/new-file.txt");
        assertTrue(resolved.startsWith(root.toRealPath()));
        assertFalse(Files.exists(resolved));
    }

    /**
     * 项目根外的绝对路径拒绝。
     */
    @Test
    void rejectsAbsolutePathOutsideRoot(@TempDir Path root) {
        PathGuard guard = new PathGuard(root.toString());
        PolicyException ex = assertThrows(PolicyException.class,
                () -> guard.resolveSafe("/etc/passwd"));
        assertTrue(ex.getMessage().contains("路径越界"));
    }

    /**
     * 用 .. 逃逸出项目根的路径拒绝。
     */
    @Test
    void rejectsParentTraversalEscape(@TempDir Path root) {
        PathGuard guard = new PathGuard(root.toString());
        assertThrows(PolicyException.class,
                () -> guard.resolveSafe("../../etc/passwd"));
    }

    /**
     * 以多个点开头的逃逸变形同样拒绝。
     */
    @Test
    void rejectsParentTraversalThroughLeadingDots(@TempDir Path root) {
        PathGuard guard = new PathGuard(root.toString());
        assertThrows(PolicyException.class,
                () -> guard.resolveSafe(".."));
    }

    /**
     * 空路径拒绝。
     */
    @Test
    void rejectsBlankPath(@TempDir Path root) {
        PathGuard guard = new PathGuard(root.toString());
        assertThrows(PolicyException.class, () -> guard.resolveSafe(""));
        assertThrows(PolicyException.class, () -> guard.resolveSafe("   "));
        assertThrows(PolicyException.class, () -> guard.resolveSafe(null));
    }

    /**
     * 指向项目根外的符号链接拒绝。
     * 最容易被漏掉的逃逸方式：路径字符串完全合法，解析后才落到外面。
     */
    @Test
    void rejectsSymlinkEscapingRoot(@TempDir Path root, @TempDir Path outside) throws IOException {
        Path outsideTarget = outside.resolve("secret.txt");
        Files.writeString(outsideTarget, "leak");

        Path linkInsideRoot = root.resolve("backdoor");
        try {
            Files.createSymbolicLink(linkInsideRoot, outside);
        } catch (UnsupportedOperationException | IOException e) {
            // 当前文件系统不支持符号链接（Windows 无管理员权限），跳过此用例
            return;
        }

        PathGuard guard = new PathGuard(root.toString());
        PolicyException ex = assertThrows(PolicyException.class,
                () -> guard.resolveSafe("backdoor/secret.txt"));
        assertTrue(ex.getMessage().contains("路径越界"));
    }

    /**
     * 根目录为 null 时拒绝，不允许无边界运行。
     */
    @Test
    void rejectNullRoot() {
        assertThrows(IllegalArgumentException.class, () -> new PathGuard(null));
        assertThrows(IllegalArgumentException.class, () -> new PathGuard(""));
        assertThrows(IllegalArgumentException.class, () -> new PathGuard("  "));
    }
}

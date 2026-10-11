package com.paicli.snapshot;

import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.errors.LockFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 残留锁自动恢复，以及失败信息的可诊断性。
 *
 * <p>背景：一次硬杀（Ctrl+C 走 SIGINT）会让 JGit 把 {@code index.lock} 留在磁盘上，
 * 之后<b>每一轮</b>快照都在同一个地方失败。现实里这个状态持续了 9 天没被发现，
 * 因为错误信息只打了 JGit 的通用外层文案。这两件事各修一半，缺一个都白搭。</p>
 */
class SnapshotStaleLockTest {

    private static SideGitManager managerFor(Path projectRoot, Path snapshotsRoot) {
        return new SideGitManager(projectRoot, new SnapshotConfig(true, snapshotsRoot, 50, java.util.List.of()));
    }

    private static Path indexLockOf(Path snapshotsRoot) throws IOException {
        try (var stream = Files.walk(snapshotsRoot)) {
            return stream.filter(p -> p.getFileName().toString().equals("index"))
                    .findFirst()
                    .map(p -> p.resolveSibling("index.lock"))
                    .orElseThrow(() -> new IOException("找不到侧仓 index"));
        }
    }

    @Test
    void staleLockIsRemovedAndSnapshotRetried(@TempDir Path project, @TempDir Path snapshots) throws Exception {
        Files.writeString(project.resolve("a.txt"), "hello");
        SideGitManager manager = managerFor(project, snapshots);
        assertNotNull(manager.preTurnSnapshot("t1", "第一次，建出侧仓"));

        // 模拟被硬杀：留一个 9 天前的 index.lock
        Path lock = indexLockOf(snapshots);
        Files.writeString(lock, "");
        Files.setLastModifiedTime(lock,
                FileTime.from(Instant.now().minus(Duration.ofDays(9))));

        Files.writeString(project.resolve("b.txt"), "world");
        TurnSnapshot snapshot = manager.preTurnSnapshot("t2", "撞上残留锁，应当自动清理后重试");

        assertNotNull(snapshot, "清掉残留锁之后应当重试成功");
        assertFalse(Files.exists(lock), "残留锁必须被删掉");
    }

    /**
     * 锁很新时不能抢：同一台机器开两个 PaiCLI 是正常用法，
     * 把对方正在用的锁删掉会直接破坏它那一侧的写入。
     */
    @Test
    void freshLockIsLeftAloneAndFailurePropagates(@TempDir Path project, @TempDir Path snapshots) throws Exception {
        Files.writeString(project.resolve("a.txt"), "hello");
        SideGitManager manager = managerFor(project, snapshots);
        manager.preTurnSnapshot("t1", "建出侧仓");

        Path lock = indexLockOf(snapshots);
        Files.writeString(lock, "");   // 刚刚创建，年龄约 0

        Files.writeString(project.resolve("b.txt"), "world");
        assertThrows(JGitInternalException.class,
                () -> manager.preTurnSnapshot("t2", "新锁不该被抢"));
        assertTrue(Files.exists(lock), "新锁必须原样保留");
    }

    // ---------- 失败信息 ----------

    /** JGit 的外层 message 是固定文案，只打它等于什么都没说；cause 里那句才有诊断价值。 */
    @Test
    void describeFailureWalksTheCauseChain() {
        LockFailedException cause = new LockFailedException(
                new java.io.File("/tmp/x/.git/index"), "Cannot lock /tmp/x/.git/index");
        JGitInternalException outer = new JGitInternalException(
                "Exception caught during execution of add command", cause);

        String described = SnapshotService.describeFailure(outer);

        assertTrue(described.contains("Exception caught during execution of add command"));
        assertTrue(described.contains("Cannot lock"), "真正的原因必须出现在信息里");
        assertTrue(described.contains("LockFailedException"));
    }

    @Test
    void describeFailureTruncatesOverlongMessages() {
        String huge = "x".repeat(500);
        String described = SnapshotService.describeFailure(new IllegalStateException(huge));

        assertTrue(described.length() < 300, "单层超长 message 要截断，避免刷屏");
        assertTrue(described.endsWith("…"));
    }

    @Test
    void describeFailureFallsBackWhenNoMessageAnywhere() {
        assertEquals("(无异常信息)", SnapshotService.describeFailure(null));
        assertTrue(SnapshotService.describeFailure(new IllegalStateException())
                .contains("IllegalStateException"));
    }
}

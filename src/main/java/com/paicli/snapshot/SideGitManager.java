package com.paicli.snapshot;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.JGitInternalException;
import org.eclipse.jgit.errors.LockFailedException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class SideGitManager {
    private static final Logger log = LoggerFactory.getLogger(SideGitManager.class);

    private static final PersonIdent SNAPSHOT_IDENT = new PersonIdent("PaiCLI Snapshot", "snapshot@paicli.local");

    /**
     * 超过这个年龄的 {@code *.lock} 判定为残留，可以删掉重试。
     *
     * JGit 只在一次 add / commit 的执行期间持有锁，正常情况下是秒级；进程被硬杀
     * （Ctrl+C 走 SIGINT、kill、崩溃）时锁会留在磁盘上，而 JGit 自己从不清理。
     * 5 分钟远大于正常持锁时长，又小到不至于让用户盯着一个已经死掉的锁干等。
     */
    private static final Duration STALE_LOCK_THRESHOLD = Duration.ofMinutes(5);

    private final Path projectRoot;
    private final SnapshotConfig config;
    private final Path gitDir;

    public SideGitManager(Path projectRoot) {
        this(projectRoot, SnapshotConfig.fromEnvironment());
    }

    public SideGitManager(Path projectRoot, SnapshotConfig config) {
        this.projectRoot = normalizeProjectRoot(projectRoot);
        this.config = config == null ? SnapshotConfig.fromEnvironment() : config;
        this.gitDir = this.config.snapshotsRoot()
                .resolve(hash(parentKey(this.projectRoot)))
                .resolve(hash(this.projectRoot.toString()))
                .resolve(".git");
    }

    public synchronized TurnSnapshot preTurnSnapshot(String turnId, String summary) throws IOException, GitAPIException {
        return createSnapshot(SnapshotPhase.PRE_TURN, turnId, summary);
    }

    public synchronized TurnSnapshot postTurnSnapshot(String turnId, String summary) throws IOException, GitAPIException {
        return createSnapshot(SnapshotPhase.POST_TURN, turnId, summary);
    }

    public synchronized TurnSnapshot preRestoreSnapshot(String turnId, String summary) throws IOException, GitAPIException {
        return createSnapshot(SnapshotPhase.PRE_RESTORE, turnId, summary);
    }

    /**
     * 建快照。撞上残留锁时自动清理并重试一次。
     *
     * <p>硬杀留锁是<b>必然会再发生</b>的：任务执行中 Ctrl+C 走的就是 SIGINT 硬杀路径，
     * 而 {@code paicli-terminal-restore} shutdown hook 只负责恢复终端属性，管不到 JGit 的锁。
     * 不自动恢复的话，一次意外中断会让之后<b>每一轮</b>快照都失败，直到有人手工删掉那个文件——
     * 实际发生过一次，挂了 9 天。</p>
     */
    public synchronized TurnSnapshot createSnapshot(SnapshotPhase phase, String turnId, String summary)
            throws IOException, GitAPIException {
        if (!config.enabled()) {
            return null;
        }
        try {
            return createSnapshotOnce(phase, turnId, summary);
        } catch (JGitInternalException e) {
            if (!releaseStaleLock(e)) {
                throw e;
            }
            // 只重试一次：如果清掉残留锁之后还是失败，那就是别的问题，重试只会把它变成死循环。
            return createSnapshotOnce(phase, turnId, summary);
        }
    }

    /**
     * 从异常链里找出 {@link LockFailedException}，确认它指向的锁确实是残留的，然后删掉。
     *
     * <p>三道闸，缺一不可：</p>
     * <ol>
     *   <li><b>必须在快照根目录之内。</b>这个侧仓完全由 PaiCLI 管理，删它的锁是安全的；
     *       而用户自己项目里的 {@code .git/index.lock} 可能正被他的 IDE 或另一个 git 命令持有，
     *       删掉会直接破坏用户的工作。路径校验用 normalize 之后的 startsWith，防 {@code ../} 穿越。</li>
     *   <li><b>必须足够旧。</b>年龄小于阈值说明可能有活着的进程正拿着它——
     *       同一台机器上开两个 PaiCLI 是正常用法，不能把对方的锁抢掉。</li>
     *   <li><b>必须是普通文件。</b>目录或符号链接不碰。</li>
     * </ol>
     *
     * <p>另外注意 {@link LockFailedException#getFile()} 返回的是<b>被锁的那个文件</b>（{@code index}），
     * 不是锁文件本身（{@code index.lock}）——直接拿它去删会删掉 git 索引，比原来的问题严重得多。
     * 锁名由 JGit 的 {@code LockFile} 约定为目标文件名加 {@code .lock}。</p>
     *
     * @return 是否真的删掉了锁（删掉了才值得重试）
     */
    private boolean releaseStaleLock(Throwable failure) {
        LockFailedException lockFailure = findLockFailure(failure);
        if (lockFailure == null || lockFailure.getFile() == null) {
            return false;
        }
        Path lockFile = canonicalize(lockFileOf(lockFailure.getFile().toPath()));
        Path snapshotsRoot = canonicalize(config.snapshotsRoot());
        if (!lockFile.startsWith(snapshotsRoot)) {
            log.warn("refusing to remove lock outside the snapshot root: {} (root={})", lockFile, snapshotsRoot);
            return false;
        }
        if (!Files.isRegularFile(lockFile)) {
            return false;
        }
        try {
            Instant modified = Files.getLastModifiedTime(lockFile).toInstant();
            Duration age = Duration.between(modified, Instant.now());
            if (age.compareTo(STALE_LOCK_THRESHOLD) < 0) {
                log.warn("snapshot lock {} is only {}s old; another PaiCLI process may still hold it",
                        lockFile, age.toSeconds());
                return false;
            }
            Files.delete(lockFile);
            log.warn("removed stale snapshot lock {} (age={}m); a previous process was killed mid-write",
                    lockFile, age.toMinutes());
            return true;
        } catch (IOException e) {
            log.warn("failed to remove stale snapshot lock {}", lockFile, e);
            return false;
        }
    }

    /** JGit 的锁文件名 = 被锁文件名 + {@code .lock}（见 {@code LockFile}）。 */
    private static Path lockFileOf(Path lockedFile) {
        String name = lockedFile.getFileName().toString();
        if (name.endsWith(".lock")) {
            return lockedFile;
        }
        return lockedFile.resolveSibling(name + ".lock");
    }

    /**
     * 解析到真实路径再比较，{@code normalize()} 不够。
     *
     * macOS 上 {@code /var}、{@code /tmp} 都是指向 {@code /private/…} 的符号链接，
     * 两边一个解析过一个没解析，{@code startsWith} 就会判否——于是本该清理的残留锁被当成
     * 「快照根目录之外的锁」放过，自动恢复失效。解析失败（文件已经不在了之类）时退回
     * normalize，宁可少删也不能删错。
     */
    private static Path canonicalize(Path path) {
        Path absolute = path.toAbsolutePath();
        try {
            return absolute.toRealPath();
        } catch (IOException e) {
            // 锁文件可能刚好在这一刻被别人删了；父目录通常还在，用它兜一层
            Path parent = absolute.getParent();
            if (parent != null) {
                try {
                    return parent.toRealPath().resolve(absolute.getFileName());
                } catch (IOException ignored) {
                    // 落到下面的 normalize
                }
            }
            return absolute.normalize();
        }
    }

    private static LockFailedException findLockFailure(Throwable failure) {
        Throwable current = failure;
        int depth = 0;
        while (current != null && depth < 8) {
            if (current instanceof LockFailedException lockFailure) {
                return lockFailure;
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    private TurnSnapshot createSnapshotOnce(SnapshotPhase phase, String turnId, String summary)
            throws IOException, GitAPIException {
        try (Git git = openGit()) {
            git.add().addFilepattern(".").call();
            git.add().setUpdate(true).addFilepattern(".").call();
            String message = phase.label() + " " + safeTurnId(turnId)
                    + (summary == null || summary.isBlank() ? "" : "\n\n" + summary.trim());
            RevCommit commit = git.commit()
                    .setAllowEmpty(true)
                    .setAuthor(SNAPSHOT_IDENT)
                    .setCommitter(SNAPSHOT_IDENT)
                    .setMessage(message)
                    .call();
            return toSnapshot(commit);
        }
    }

    public synchronized List<TurnSnapshot> listSnapshots(int limit) throws IOException, GitAPIException {
        if (!config.enabled() || !Files.exists(gitDir.resolve("config"))) {
            return List.of();
        }
        int max = limit <= 0 ? config.maxSnapshots() : limit;
        List<TurnSnapshot> snapshots = new ArrayList<>();
        try (Git git = openGit()) {
            for (RevCommit commit : git.log().setMaxCount(max).call()) {
                snapshots.add(toSnapshot(commit));
            }
        }
        return snapshots;
    }

    public synchronized List<TurnSnapshot> listPreTurnSnapshots(int limit) throws IOException, GitAPIException {
        return listSnapshots(limit <= 0 ? config.maxSnapshots() * 4 : limit).stream()
                .filter(snapshot -> snapshot.phase() == SnapshotPhase.PRE_TURN)
                .limit(limit <= 0 ? config.maxSnapshots() : limit)
                .toList();
    }

    public synchronized RestoreResult restorePreTurn(int offset) throws IOException, GitAPIException {
        if (!config.enabled()) {
            return RestoreResult.failure("快照功能已关闭");
        }
        int normalizedOffset = Math.max(1, offset);
        List<TurnSnapshot> preTurns = listPreTurnSnapshots(Math.max(normalizedOffset, config.maxSnapshots()));
        if (preTurns.size() < normalizedOffset) {
            return RestoreResult.failure("找不到最近第 " + normalizedOffset + " 个 pre-turn 快照");
        }
        TurnSnapshot target = preTurns.get(normalizedOffset - 1);
        TurnSnapshot current = preRestoreSnapshot("restore-" + Instant.now().toEpochMilli(),
                "Before restoring " + target.shortCommitId());
        try (Git git = openGit(); Repository repository = git.getRepository()) {
            Map<String, ObjectId> targetTree = treeEntries(repository, ObjectId.fromString(target.commitId()));
            Map<String, ObjectId> currentTree = current == null
                    ? Map.of()
                    : treeEntries(repository, ObjectId.fromString(current.commitId()));
            List<String> removed = deleteTrackedFilesMissingFromTarget(currentTree, targetTree);
            List<String> restored = writeTargetTree(repository, targetTree);
            return RestoreResult.success(target.commitId(), restored, removed);
        }
    }

    public synchronized String formatStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("📸 Side-Git 快照状态\n");
        sb.append("   状态: ").append(config.enabled() ? "启用" : "关闭").append('\n');
        sb.append("   项目根: ").append(projectRoot).append('\n');
        sb.append("   Side-Git: ").append(gitDir).append('\n');
        sb.append("   最大展示/保留数: ").append(config.maxSnapshots()).append('\n');
        sb.append("   排除: ").append(String.join(", ", config.excludes())).append('\n');
        try {
            List<TurnSnapshot> snapshots = listSnapshots(1);
            if (snapshots.isEmpty()) {
                sb.append("   最近快照: 暂无");
            } else {
                TurnSnapshot latest = snapshots.get(0);
                sb.append("   最近快照: ")
                        .append(latest.phase().label())
                        .append(" ")
                        .append(latest.shortCommitId())
                        .append(" ")
                        .append(latest.createdAt());
            }
        } catch (Exception e) {
            sb.append("   最近快照: 读取失败 - ").append(e.getMessage());
        }
        return sb.toString();
    }

    public synchronized String cleanSnapshots() {
        if (!Files.exists(gitDir)) {
            return "📭 暂无 Side-Git 快照目录";
        }
        try {
            deleteRecursively(gitDir.getParent());
            return "🧹 已清理当前项目的 Side-Git 快照目录: " + gitDir.getParent();
        } catch (IOException e) {
            return "❌ 清理快照失败: " + e.getMessage();
        }
    }

    public Path gitDir() {
        return gitDir;
    }

    public Path projectRoot() {
        return projectRoot;
    }

    public SnapshotConfig config() {
        return config;
    }

    private Git openGit() throws IOException, GitAPIException {
        Files.createDirectories(gitDir.getParent());
        if (!Files.exists(gitDir.resolve("config"))) {
            Git.init()
                    .setGitDir(gitDir.toFile())
                    .setDirectory(projectRoot.toFile())
                    .call()
                    .close();
        }
        writeExcludeFile();
        Repository repository = new FileRepositoryBuilder()
                .setGitDir(gitDir.toFile())
                .setWorkTree(projectRoot.toFile())
                .build();
        return new Git(repository);
    }

    private void writeExcludeFile() throws IOException {
        Path info = gitDir.resolve("info");
        Files.createDirectories(info);
        StringBuilder sb = new StringBuilder("# Managed by PaiCLI side-history snapshots\n");
        for (String exclude : config.excludes()) {
            sb.append(exclude).append('\n');
        }
        Files.writeString(info.resolve("exclude"), sb.toString(), StandardCharsets.UTF_8);
    }

    private TurnSnapshot toSnapshot(RevCommit commit) {
        String firstLine = Optional.ofNullable(commit.getShortMessage()).orElse("");
        String[] parts = firstLine.split("\\s+", 2);
        SnapshotPhase phase = parsePhase(parts.length > 0 ? parts[0] : "");
        String turnId = parts.length > 1 ? parts[1] : "";
        return new TurnSnapshot(
                commit.getId().name(),
                phase,
                turnId,
                Instant.ofEpochSecond(commit.getCommitTime()),
                firstLine
        );
    }

    private SnapshotPhase parsePhase(String value) {
        for (SnapshotPhase phase : SnapshotPhase.values()) {
            if (phase.label().equals(value)) {
                return phase;
            }
        }
        return SnapshotPhase.POST_TURN;
    }

    private Map<String, ObjectId> treeEntries(Repository repository, ObjectId commitId) throws IOException {
        Map<String, ObjectId> entries = new LinkedHashMap<>();
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(commitId);
            try (TreeWalk treeWalk = new TreeWalk(repository)) {
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);
                while (treeWalk.next()) {
                    String path = treeWalk.getPathString();
                    if (!isExcluded(path)) {
                        entries.put(path, treeWalk.getObjectId(0));
                    }
                }
            }
        }
        return entries;
    }

    private List<String> deleteTrackedFilesMissingFromTarget(Map<String, ObjectId> currentTree,
                                                             Map<String, ObjectId> targetTree) throws IOException {
        List<String> removed = new ArrayList<>();
        for (String path : currentTree.keySet()) {
            if (targetTree.containsKey(path) || isExcluded(path)) {
                continue;
            }
            Path file = projectRoot.resolve(path).normalize();
            if (!file.startsWith(projectRoot) || !Files.exists(file) || Files.isDirectory(file)) {
                continue;
            }
            Files.deleteIfExists(file);
            removed.add(path);
            pruneEmptyParents(file.getParent());
        }
        return removed;
    }

    private List<String> writeTargetTree(Repository repository, Map<String, ObjectId> targetTree) throws IOException {
        List<String> restored = new ArrayList<>();
        for (Map.Entry<String, ObjectId> entry : targetTree.entrySet()) {
            String path = entry.getKey();
            if (isExcluded(path)) {
                continue;
            }
            Path file = projectRoot.resolve(path).normalize();
            if (!file.startsWith(projectRoot)) {
                continue;
            }
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            ObjectLoader loader = repository.open(entry.getValue());
            Files.write(file, loader.getBytes());
            restored.add(path);
        }
        return restored;
    }

    private void pruneEmptyParents(Path dir) throws IOException {
        Path current = dir;
        while (current != null && current.startsWith(projectRoot) && !current.equals(projectRoot)) {
            try (var stream = Files.list(current)) {
                if (stream.findAny().isPresent()) {
                    return;
                }
            }
            Files.deleteIfExists(current);
            current = current.getParent();
        }
    }

    private boolean isExcluded(String relative) {
        String normalized = relative.replace('\\', '/');
        for (String raw : config.excludes()) {
            String pattern = raw == null ? "" : raw.trim().replace('\\', '/');
            if (pattern.isEmpty()) {
                continue;
            }
            if (pattern.endsWith("/")) {
                pattern = pattern.substring(0, pattern.length() - 1);
            }
            if (normalized.equals(pattern) || normalized.startsWith(pattern + "/")) {
                return true;
            }
            if (pattern.contains("*")) {
                PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
                Path fileName = Path.of(normalized).getFileName();
                if (fileName != null && matcher.matches(fileName)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static Path normalizeProjectRoot(Path path) {
        Path root = path == null ? Path.of(System.getProperty("user.dir")) : path;
        return root.toAbsolutePath().normalize();
    }

    private static String parentKey(Path path) {
        Path parent = path.getParent();
        return parent == null ? path.toString() : parent.toString();
    }

    private static String safeTurnId(String turnId) {
        return turnId == null || turnId.isBlank() ? "turn-" + Instant.now().toEpochMilli() : turnId.trim();
    }

    private static String hash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", bytes[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

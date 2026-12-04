package com.paicli.policy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Linux 沙箱里「受保护但还不存在」的路径用的占位：命令开始前在宿主机上放一个空目录或空文件，
 * 只读挂进沙箱，命令就新建不了它；命令结束、没有别的命令还在用时再删掉。
 *
 * <p>为什么要占位：bubblewrap 只能挂载到已经存在的路径上。项目里没有 .paicli 时什么都不挂，
 * 沙箱里的命令就能新建 .paicli/mcp.json，yagent 下次启动会执行里面的命令。macOS 的规则按路径写，
 * 不存在的路径一样拦得住，Linux 只能这样补。思路和清理规则照搬 OpenAI Codex 的 synthetic mount
 * （codex-rs/linux-sandbox/src/bwrap.rs、linux_run_main.rs，Apache-2.0，提交 4f9e717，2026-11-09）。</p>
 *
 * <p>登记表放在 ~/.paicli/sandbox/placeholders：每个占位路径一个标记目录，里面每条正在跑的命令一个
 * {@code <pid>-<序号>} 文件。最后一个还活着的使用者释放时才删占位，所以并发的命令、同一项目上的
 * 另一个 yagent 进程不会把别人还在用的占位删掉——在宿主机上删掉挂载点，另一个沙箱里的只读挂载会被内核
 * 顺带卸掉，保护就没了。yagent 被强杀留下的占位，下次碰到时按死进程的标记认出来，用完照样清掉。
 * 登记表在 ~/.paicli 下，沙箱里看不到（~/.paicli 整个藏起来），改不了。</p>
 *
 * <p>只删「还是空的」占位：使用期间有人在宿主机上往里写了东西，就当它已经是真文件，留着。</p>
 */
final class SandboxPlaceholders {

    private static final Logger log = LoggerFactory.getLogger(SandboxPlaceholders.class);
    /** 同一个 JVM 里只能有一个线程持有文件锁，否则 FileChannel.lock 抛 OverlappingFileLockException。 */
    private static final Object JVM_LOCK = new Object();
    private static final AtomicLong SEQUENCE = new AtomicLong();

    enum Kind { DIRECTORY, FILE }

    /** 一次占用：命令结束后交回 {@link #release}。 */
    record Lease(Path path, Kind kind, Path marker) {
    }

    private final Path registryRoot;
    private final long pid;

    SandboxPlaceholders(Path registryRoot) {
        this(registryRoot, ProcessHandle.current().pid());
    }

    SandboxPlaceholders(Path registryRoot, long pid) {
        this.registryRoot = registryRoot;
        this.pid = pid;
    }

    /**
     * 在 {@code path} 上放（或复用）一个占位。路径已经是真实存在的东西（不是占位）时返回 null，
     * 调用方按已有的受保护路径只读挂载即可。
     */
    Lease acquire(Path path, Kind kind) throws IOException {
        synchronized (JVM_LOCK) {
            Files.createDirectories(registryRoot);
            try (FileChannel channel = FileChannel.open(registryRoot.resolve(".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                Path markers = registryRoot.resolve(key(path));
                boolean registered = Files.isDirectory(markers);
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                    if (!registered || !isEmptyPlaceholder(path, kind)) {
                        // 不是我们放的，或者已经有人往里写了东西：当真文件处理，别再把它当占位删
                        if (registered && !hasLiveOwner(markers)) {
                            deleteRecursively(markers);
                        }
                        return null;
                    }
                    // 登记过、还是空的：别的命令正在用，或者上次强杀留下的，接着用
                } else {
                    create(path, kind);
                }
                Files.createDirectories(markers);
                Path marker = markers.resolve(pid + "-" + SEQUENCE.incrementAndGet());
                Files.writeString(marker, path.toString(), StandardCharsets.UTF_8);
                return new Lease(path, kind, marker);
            }
        }
    }

    /** 交还一次占用；没有活着的使用者了就删掉占位（只删还是空的）。不抛异常：清理失败只记日志。 */
    void release(Lease lease) {
        if (lease == null) {
            return;
        }
        synchronized (JVM_LOCK) {
            try (FileChannel channel = FileChannel.open(registryRoot.resolve(".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                Files.deleteIfExists(lease.marker());
                Path markers = lease.marker().getParent();
                if (hasLiveOwner(markers)) {
                    return;
                }
                if (isEmptyPlaceholder(lease.path(), lease.kind())) {
                    Files.deleteIfExists(lease.path());
                }
                deleteRecursively(markers);
            } catch (IOException e) {
                log.warn("Failed to clean up sandbox placeholder {}: {}", lease.path(), e.getMessage());
            }
        }
    }

    private static void create(Path path, Kind kind) throws IOException {
        try {
            if (kind == Kind.DIRECTORY) {
                Files.createDirectory(path);
            } else {
                Files.createFile(path);
            }
        } catch (FileAlreadyExistsException e) {
            // 刚好被别人建了：下面照常登记，release 时按「是不是还空着」决定删不删
        }
    }

    static boolean isEmptyPlaceholder(Path path, Kind kind) {
        try {
            if (kind == Kind.DIRECTORY) {
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    return false;
                }
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(path)) {
                    return !entries.iterator().hasNext();
                }
            }
            return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** 标记目录里还有活着的进程登记的条目；顺手删掉死进程留下的。 */
    private static boolean hasLiveOwner(Path markers) throws IOException {
        if (!Files.isDirectory(markers)) {
            return false;
        }
        boolean live = false;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(markers)) {
            for (Path entry : entries) {
                if (isAlive(entry.getFileName().toString())) {
                    live = true;
                } else {
                    Files.deleteIfExists(entry);
                }
            }
        } catch (NoSuchFileException e) {
            return false;
        }
        return live;
    }

    private static boolean isAlive(String markerName) {
        int dash = markerName.indexOf('-');
        try {
            long owner = Long.parseLong(dash < 0 ? markerName : markerName.substring(0, dash));
            return ProcessHandle.of(owner).map(ProcessHandle::isAlive).orElse(false);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path entry : entries) {
                Files.deleteIfExists(entry);
            }
        }
        Files.deleteIfExists(dir);
    }

    static String key(Path path) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(path.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

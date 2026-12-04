package com.paicli.policy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Linux 上的命令沙箱：每条命令包在 bubblewrap（{@code bwrap}）里，给它搭一个和 macOS Seatbelt 规则对等的视图。
 *
 * <p>和 macOS 一一对应的部分：</p>
 * <ul>
 *   <li>全盘只读挂载（{@code --ro-bind / /}），项目目录和额外配置的目录可写；</li>
 *   <li>受保护路径（.git/hooks、.git/config、.paicli、.vscode、PAI.md、.env…）只读挂载盖回去；还不存在的放占位
 *       （见 {@link SandboxPlaceholders}）；它们的上级目录自己挂到自己身上——挂载点不能改名、不能删，
 *       「把 .git 改名、写 hooks、再改回来」就绕不过去；</li>
 *   <li>凭据目录换成 000 权限的空目录，凭据文件换成 000 权限的空文件：文件名看得到，内容读不到；
 *       ~/.paicli 只露出 skill 目录；</li>
 *   <li>默认 {@code --unshare-net}：新的网络命名空间里只有自己的回环网卡，本机端口（包括代理）也连不上；</li>
 *   <li>独立的 user / pid / IPC 命名空间，新挂一份 /proc：看不到、发不了信号给沙箱外的进程，
 *       也就碰不到沙箱外 JVM（首先是 yagent 自己）的 attach 通道；{@code --new-session} 让命令拿不到
 *       yagent 的终端，没法往里塞按键（TIOCSTI）。</li>
 * </ul>
 *
 * <p>Linux 特有的部分：macOS 的规则能按类型禁 unix socket，Linux 只能让它们「看不见」。所以 /tmp 换成 yagent
 * 这个进程私有的目录（X11、tmux、ssh-agent、Chrome、其他 JVM 的 socket 都在宿主机的 /tmp 里），/run 整个换成
 * 空的 tmpfs（D-Bus、systemd、docker.sock、systemd-resolved 都在这里），~/.docker 整个藏起来（Docker Desktop
 * 的 socket 在里面）。抽象命名空间的 unix socket（比如 X11 的 {@code @/tmp/.X11-unix/X0}）跟着网络命名空间走，
 * 断网时一并隔开；允许联网时连得上，这是已知边界。</p>
 *
 * <p>参数顺序、占位和遮罩的做法参考 OpenAI Codex 的 bubblewrap 实现（codex-rs/linux-sandbox/src/bwrap.rs，
 * Apache-2.0，提交 4f9e717，2026-11-09），按 Java 的条件改写：不用 0.5 版才有的 {@code --perms}
 * （RHEL 8/9 自带的还是 0.4），遮罩改用宿主机上预先建好的 000 权限空目录 / 空文件；
 * Codex 用 seccomp 补的那部分（挡 vsock）Java 加不了，所以 WSL 上不启用。</p>
 */
final class LinuxBubblewrap {

    private static final Logger log = LoggerFactory.getLogger(LinuxBubblewrap.class);

    /** 只认系统目录里的 bwrap，不从 PATH 找：PATH 里可能有项目里的目录，沙箱里的命令能往里放一个假的。 */
    static final List<String> CANDIDATES = List.of(
            "/usr/bin/bwrap", "/bin/bwrap", "/usr/local/bin/bwrap", "/run/current-system/sw/bin/bwrap");
    /**
     * 只在 Linux 上额外藏起来的位置。~/.docker 里有 Docker Desktop 的 socket（连上就能挂载整个宿主机）；
     * 没有钥匙串的 Linux 上，浏览器 cookie 基本等于明文；GNOME 钥匙串和 pass 的数据也在主目录里。
     */
    static final List<String> HIDDEN_IN_HOME = List.of(
            ".docker", ".mozilla", ".config/google-chrome", ".config/chromium", ".local/share/keyrings",
            ".password-store");

    private static final Comparator<Path> BY_DEPTH = Comparator.comparingInt(Path::getNameCount);
    private static final Set<PosixFilePermission> NO_PERMISSIONS = PosixFilePermissions.fromString("---------");
    private static final Set<PosixFilePermission> OWNER_ALL = PosixFilePermissions.fromString("rwx------");

    /** 一条命令的输入：路径都已经规范成真实路径。 */
    record Request(String shellCommand, Path project, List<Path> writableRoots,
                   List<CommandSandbox.ProtectedPath> protectedPaths, List<Path> hiddenPaths,
                   Path paicliHome, List<Path> paicliReadable) {
    }

    private record Hidden(Path path, List<Path> readable) {
    }

    private final Path bwrap;
    private final boolean network;
    private final Supplier<Path> privateTmp;
    private final SandboxPlaceholders placeholders;

    LinuxBubblewrap(Path bwrap, boolean network, Supplier<Path> privateTmp, SandboxPlaceholders placeholders) {
        this.bwrap = bwrap;
        this.network = network;
        this.privateTmp = privateTmp;
        this.placeholders = placeholders;
    }

    Path bwrap() {
        return bwrap;
    }

    /** 宿主机上挂成沙箱里 /tmp 的那个目录。 */
    Path privateTmp() {
        return privateTmp.get();
    }

    /** 拼好 bwrap 命令行；命令结束后要 close 返回值，交还占位。 */
    CommandSandbox.Launch launch(Request request) throws IOException {
        List<SandboxPlaceholders.Lease> leases = new ArrayList<>();
        try {
            List<String> args = arguments(request, leases);
            return new CommandSandbox.Launch(args, () -> leases.forEach(placeholders::release));
        } catch (IOException | RuntimeException e) {
            leases.forEach(placeholders::release);
            throw e;
        }
    }

    private List<String> arguments(Request request, List<SandboxPlaceholders.Lease> leases) throws IOException {
        List<String> args = new ArrayList<>();
        args.add(bwrap.toString());
        Collections.addAll(args, "--new-session", "--die-with-parent",
                // 显式要 user 命名空间：uid 0 运行时 bwrap 不会自己开（Codex 同样的做法）
                "--unshare-user", "--unshare-pid", "--unshare-ipc");
        if (!network) {
            args.add("--unshare-net");
        }
        Collections.addAll(args, "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc");
        hideRun(args);
        Collections.addAll(args, "--bind", CommandSandbox.canonical(privateTmp.get()).toString(), "/tmp");

        List<Path> writable = request.writableRoots().stream()
                .filter(path -> Files.isDirectory(path))
                .distinct()
                .sorted(BY_DEPTH)
                .toList();
        List<Hidden> hidden = hiddenTargets(request, writable);
        Set<Path> placed = new LinkedHashSet<>();

        // 顺序照 Codex：先藏「在所有可写目录之外、但里面有可写目录」的位置（在 tmpfs 里先把挂载点建好）；
        // 再按深度逐个挂可写目录，每个挂完马上补它里面的受保护路径和要藏的位置；最后藏和可写目录无关的。
        for (Hidden target : hidden) {
            if (owner(target.path(), writable) == null && !inside(writable, target.path()).isEmpty()) {
                appendHide(args, target, writable);
            }
        }
        for (Path root : writable) {
            bind(args, "--bind", root);
            List<CommandSandbox.ProtectedPath> owned = request.protectedPaths().stream()
                    .filter(entry -> root.equals(owner(entry.path(), writable)))
                    .sorted(Comparator.comparing(CommandSandbox.ProtectedPath::path, BY_DEPTH))
                    .toList();
            appendProtected(args, root, owned, placed, leases);
            for (Hidden target : hidden) {
                if (root.equals(owner(target.path(), writable))) {
                    appendHide(args, target, writable);
                }
            }
        }
        for (Hidden target : hidden) {
            if (owner(target.path(), writable) == null && inside(writable, target.path()).isEmpty()) {
                appendHide(args, target, writable);
            }
        }

        Collections.addAll(args, "--chdir", request.project().toString(), "--cap-drop", "ALL",
                "--", "bash", "-c", request.shellCommand());
        return args;
    }

    /**
     * /run 换成空的 tmpfs：D-Bus（能让 systemd 在沙箱外起进程）、systemd 用户实例、docker.sock、
     * systemd-resolved（断网时也能拿它做 DNS 外传）都在这里。符号链接原样保留（NixOS 的
     * /run/current-system 在 PATH 里）；允许联网时把 resolv.conf 指向的那个文件挂回来。
     */
    private void hideRun(List<String> args) {
        Path run = Path.of("/run");
        if (Files.isDirectory(run, LinkOption.NOFOLLOW_LINKS)) {
            Collections.addAll(args, "--tmpfs", "/run");
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(run)) {
                for (Path entry : entries) {
                    if (Files.isSymbolicLink(entry)) {
                        Collections.addAll(args, "--symlink", Files.readSymbolicLink(entry).toString(), entry.toString());
                    }
                }
            } catch (IOException e) {
                log.debug("Cannot list /run: {}", e.getMessage());
            }
            if (network) {
                try {
                    Path resolv = Path.of("/etc/resolv.conf").toRealPath();
                    if (resolv.startsWith(run)) {
                        bind(args, "--ro-bind", resolv);
                    }
                } catch (IOException e) {
                    log.debug("Cannot resolve /etc/resolv.conf: {}", e.getMessage());
                }
            }
        }
        // 老系统上 /var/run 是单独的目录而不是指向 /run 的链接
        if (Files.isDirectory(Path.of("/var/run"), LinkOption.NOFOLLOW_LINKS)) {
            Collections.addAll(args, "--tmpfs", "/var/run");
        }
    }

    /**
     * 受保护路径：上级目录自己挂自己（钉住，不能改名、不能删），已有的只读挂载，不存在的放占位。
     * 只处理归 {@code root} 管的那些（落在它下面、又不在更深的可写目录里）。
     */
    private void appendProtected(List<String> args, Path root, List<CommandSandbox.ProtectedPath> entries,
                                 Set<Path> placed, List<SandboxPlaceholders.Lease> leases) throws IOException {
        Set<Path> pins = new LinkedHashSet<>();
        Set<Path> readOnly = new LinkedHashSet<>();
        for (CommandSandbox.ProtectedPath entry : entries) {
            Path path = entry.path();
            if (placed.stream().anyMatch(path::startsWith)) {
                continue;
            }
            if (path.equals(root)) {
                readOnly.add(path);
                continue;
            }
            Path relative = root.relativize(path);
            Path current = root;
            boolean settled = false;
            for (int i = 0; i < relative.getNameCount() - 1 && !settled; i++) {
                current = current.resolve(relative.getName(i));
                if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    // 上级就不存在（比如还不是 git 仓库）：在第一个缺的那一级放空目录，整串都建不出来。
                    // 必须是目录：空的 .git 文件会让上层仓库的 git 报 invalid gitfile format，空目录会被忽略。
                    // 主目录里的不放（见 ProtectedPath），这条路径就挡不住新建
                    if (entry.parentPlaceholder()) {
                        placeholder(current, SandboxPlaceholders.Kind.DIRECTORY, leases);
                        placed.add(current);
                        readOnly.add(current);
                    }
                    settled = true;
                } else if (Files.isSymbolicLink(current)) {
                    log.warn("Sandbox cannot protect {}: {} is a symlink inside a writable root", path, current);
                    settled = true;
                } else if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    // 比如 git worktree 里的 .git 是个文件：整个只读，免得被改成指向别处
                    readOnly.add(current);
                    settled = true;
                } else if (joinPlaceholder(current, SandboxPlaceholders.Kind.DIRECTORY, leases)) {
                    // 别的命令正在用的占位（或者强杀留下的）：一起用，不能钉成可写再往里建东西，否则它就删不掉了
                    placed.add(current);
                    readOnly.add(current);
                    settled = true;
                } else {
                    pins.add(current);
                }
            }
            if (settled) {
                continue;
            }
            if (Files.isSymbolicLink(path)) {
                log.warn("Sandbox cannot protect {}: it is a symlink inside a writable root", path);
            } else if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                SandboxPlaceholders.Kind actual = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                        ? SandboxPlaceholders.Kind.DIRECTORY : SandboxPlaceholders.Kind.FILE;
                if (joinPlaceholder(path, actual, leases)) {
                    placed.add(path);
                }
                readOnly.add(path);
            } else if (entry.placeholder()) {
                placeholder(path, entry.directory() ? SandboxPlaceholders.Kind.DIRECTORY : SandboxPlaceholders.Kind.FILE,
                        leases);
                placed.add(path);
                readOnly.add(path);
            }
        }
        for (Path pin : pins) {
            bind(args, "--bind", pin);
        }
        for (Path path : readOnly.stream().sorted(BY_DEPTH).toList()) {
            bind(args, "--ro-bind", path);
        }
    }

    private void placeholder(Path path, SandboxPlaceholders.Kind kind, List<SandboxPlaceholders.Lease> leases)
            throws IOException {
        SandboxPlaceholders.Lease lease = placeholders.acquire(path, kind);
        if (lease != null) {
            leases.add(lease);
        }
    }

    /**
     * 已经存在的空路径可能是别的命令正在用的占位，或者 yagent 被强杀时留下的：去登记表里认领一次。
     * 登记过的返回 true（命令结束后按占位交还）；没登记过的是真文件，返回 false。只有空的才去问（Codex 同样的做法）。
     */
    private boolean joinPlaceholder(Path path, SandboxPlaceholders.Kind kind, List<SandboxPlaceholders.Lease> leases)
            throws IOException {
        if (!SandboxPlaceholders.isEmptyPlaceholder(path, kind)) {
            return false;
        }
        SandboxPlaceholders.Lease lease = placeholders.acquire(path, kind);
        if (lease == null) {
            return false;
        }
        leases.add(lease);
        return true;
    }

    /** 要藏的位置：已存在的凭据（嵌在另一个要藏的目录里的跳过），加上只露 skill 目录的 ~/.paicli。 */
    private static List<Hidden> hiddenTargets(Request request, List<Path> writable) {
        List<Hidden> result = new ArrayList<>();
        List<Path> candidates = request.hiddenPaths().stream()
                .filter(path -> Files.exists(path, LinkOption.NOFOLLOW_LINKS))
                .distinct()
                .sorted(BY_DEPTH)
                .toList();
        for (Path path : candidates) {
            if (writable.contains(path) || result.stream().anyMatch(hidden -> path.startsWith(hidden.path()))) {
                continue;
            }
            result.add(new Hidden(path, List.of()));
        }
        Path paicli = request.paicliHome();
        if (Files.isDirectory(paicli) && !writable.contains(paicli)
                && result.stream().noneMatch(hidden -> paicli.startsWith(hidden.path()))) {
            List<Path> readable = request.paicliReadable().stream().filter(Files::exists).toList();
            result.add(new Hidden(paicli, readable));
        }
        return result;
    }

    /**
     * 藏一个位置。文件换成 000 权限的空文件；目录换成 000 权限的空目录。目录里要露出几个子目录
     * （~/.paicli 的 skill 目录），或者里面有可写目录时，改用 tmpfs：先把这些挂载点建好再改成只读。
     */
    private static void appendHide(List<String> args, Hidden target, List<Path> writable) throws IOException {
        Path path = target.path();
        if (!Files.isDirectory(path)) {
            Collections.addAll(args, "--ro-bind", State.maskFile().toString(), path.toString());
            return;
        }
        List<Path> descendants = writable.stream()
                .filter(root -> root.startsWith(path) && !root.equals(path))
                .sorted(BY_DEPTH)
                .toList();
        if (target.readable().isEmpty() && descendants.isEmpty()) {
            Collections.addAll(args, "--ro-bind", State.maskDir().toString(), path.toString());
            return;
        }
        Collections.addAll(args, "--tmpfs", path.toString());
        for (Path readable : target.readable()) {
            if (Files.isSymbolicLink(readable)) {
                // skill 目录是指向别处的链接时原样建回来，链接指向的位置本来就可读
                Collections.addAll(args, "--symlink", Files.readSymbolicLink(readable).toString(), readable.toString());
            } else {
                bind(args, "--ro-bind", readable);
            }
        }
        for (Path descendant : descendants) {
            Path current = path;
            for (Path part : path.relativize(descendant)) {
                current = current.resolve(part);
                Collections.addAll(args, "--dir", current.toString());
            }
        }
        Collections.addAll(args, "--remount-ro", path.toString());
    }

    /** 管着 {@code path} 的可写目录：包含它的最深的那个；不在任何可写目录里时为 null。 */
    private static Path owner(Path path, List<Path> writable) {
        return writable.stream().filter(path::startsWith).max(BY_DEPTH).orElse(null);
    }

    private static List<Path> inside(List<Path> writable, Path dir) {
        return writable.stream().filter(root -> root.startsWith(dir)).toList();
    }

    private static void bind(List<String> args, String option, Path path) {
        Collections.addAll(args, option, path.toString(), path.toString());
    }

    /** 系统目录里找 bwrap；找不到返回 null。 */
    static Path locate() {
        for (String candidate : CANDIDATES) {
            Path path = Path.of(candidate);
            if (Files.isRegularFile(path) && Files.isExecutable(path)) {
                return path;
            }
        }
        return null;
    }

    static boolean isWsl(String osRelease, String distroName) {
        return (osRelease != null && osRelease.toLowerCase(Locale.ROOT).contains("microsoft"))
                || (distroName != null && !distroName.isBlank());
    }

    /**
     * 这台机器上能不能用：能用返回 null，否则返回原因。拿和真实命令同样的命名空间、挂载组合跑一次 /bin/sh -c true，
     * 「内核不让非特权用户建 user 命名空间」「Ubuntu 24.04 起 AppArmor 限制」「yagent 自己跑在容器里、挂不了 /proc」
     * 这类问题都在这里暴露，而不是每条命令都失败。
     */
    static String probe() {
        String osRelease = null;
        try {
            osRelease = Files.readString(Path.of("/proc/sys/kernel/osrelease"), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // 读不到就按不是 WSL 处理
        }
        if (isWsl(osRelease, System.getenv("WSL_DISTRO_NAME"))) {
            return "WSL 上不启用：WSL2 的 vsock 能直接启动 Windows 进程，Codex 用 seccomp 挡，Java 这边加不了";
        }
        Path bwrap = locate();
        if (bwrap == null) {
            return "找不到 bubblewrap（bwrap），Linux 上的命令沙箱靠它，装上即可"
                    + "（Debian / Ubuntu：apt install bubblewrap；Fedora / RHEL：dnf install bubblewrap）";
        }
        Path dir = null;
        try {
            dir = Files.createTempDirectory("paicli-sandbox-probe-");
            Path tmp = Files.createDirectory(dir.resolve("tmp"));
            Path work = Files.createDirectory(dir.resolve("work"));
            Path hiddenDir = Files.createDirectory(work.resolve("hidden-dir"));
            Path hiddenFile = Files.createFile(work.resolve("hidden-file"));
            Path tmpfs = Files.createDirectory(work.resolve("tmpfs"));
            List<String> argv = new ArrayList<>();
            Collections.addAll(argv, bwrap.toString(), "--new-session", "--die-with-parent",
                    "--unshare-user", "--unshare-pid", "--unshare-ipc", "--unshare-net",
                    "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc");
            if (Files.isDirectory(Path.of("/run"), LinkOption.NOFOLLOW_LINKS)) {
                Collections.addAll(argv, "--tmpfs", "/run");
            }
            Collections.addAll(argv, "--bind", tmp.toString(), "/tmp",
                    "--bind", work.toString(), work.toString(),
                    "--ro-bind", State.maskDir().toString(), hiddenDir.toString(),
                    "--ro-bind", State.maskFile().toString(), hiddenFile.toString(),
                    "--tmpfs", tmpfs.toString(), "--dir", tmpfs.resolve("sub").toString(),
                    "--remount-ro", tmpfs.toString(),
                    "--chdir", work.toString(), "--cap-drop", "ALL", "--", "/bin/sh", "-c", "true");
            Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "bubblewrap 探测超时";
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) {
                log.warn("bubblewrap probe failed: exit={}, output={}", process.exitValue(), output);
                return "bubblewrap 无法启用（常见原因：内核或 AppArmor 不允许非特权用户建 user 命名空间，"
                        + "或者 yagent 本身跑在容器里）：" + output;
            }
            log.info("Command sandbox available (Linux bubblewrap {})", bwrap);
            return null;
        } catch (IOException e) {
            return "bubblewrap 探测失败: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "bubblewrap 探测被中断";
        } finally {
            if (dir != null) {
                State.deleteTree(dir);
            }
        }
    }

    /**
     * 进程级的几样东西，放在宿主机临时目录下、按需创建：000 权限的空目录和空文件（遮罩的来源），
     * 以及挂成沙箱里 /tmp 的私有目录。系统清理临时目录把它们删了时下次用到再建；yagent 退出时删掉。
     * 它们在宿主机的 /tmp 下面，沙箱里的 /tmp 换成了私有目录，看不到它们。
     */
    static final class State {
        private static Path root;

        private State() {
        }

        static synchronized Path maskDir() throws IOException {
            Path dir = root().resolve("mask-dir");
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(dir);
                Files.setPosixFilePermissions(dir, NO_PERMISSIONS);
            }
            return dir;
        }

        static synchronized Path maskFile() throws IOException {
            Path file = root().resolve("mask-file");
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.createFile(file);
                Files.setPosixFilePermissions(file, NO_PERMISSIONS);
            }
            return file;
        }

        /** 生产环境用的私有 /tmp。 */
        static synchronized Path privateTmp() {
            try {
                Path tmp = root().resolve("tmp");
                if (!Files.isDirectory(tmp, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectory(tmp);
                    Files.setPosixFilePermissions(tmp, OWNER_ALL);
                }
                return tmp;
            } catch (IOException e) {
                throw new IllegalStateException("建不了沙箱的私有 /tmp: " + e.getMessage(), e);
            }
        }

        private static Path root() throws IOException {
            if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                boolean first = root == null;
                root = Files.createTempDirectory("paicli-sandbox-");
                if (first) {
                    Thread hook = new Thread(() -> {
                        synchronized (State.class) {
                            deleteTree(root);
                        }
                    }, "paicli-sandbox-cleanup");
                    Runtime.getRuntime().addShutdownHook(hook);
                }
            }
            return root;
        }

        /** 尽力删除整棵目录：沙箱里的命令可能建了没有权限的目录，先把权限改回来再删。 */
        static void deleteTree(Path path) {
            if (path == null) {
                return;
            }
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.setPosixFilePermissions(path, OWNER_ALL);
                } catch (IOException | UnsupportedOperationException ignored) {
                    // 改不了就试着直接删
                }
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(path)) {
                    for (Path entry : entries) {
                        deleteTree(entry);
                    }
                } catch (IOException ignored) {
                    // 尽力而为
                }
            }
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // 尽力而为
            }
        }
    }
}

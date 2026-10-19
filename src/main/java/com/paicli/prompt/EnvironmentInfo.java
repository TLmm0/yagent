package com.paicli.prompt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * system prompt 里 Runtime Context 的环境信息：操作系统、执行命令用的 shell、项目根目录、git 分支和改动、当前模型。
 *
 * <p>为什么要有：以前只给日期和时区，模型不知道自己在 macOS 上（{@code sed -i} 要写成 {@code sed -i ''}），
 * 不知道项目在哪、有没有未提交的改动，动 git 之前没有依据。</p>
 *
 * <p>git 部分每个项目根在进程里只取一次：system prompt 每次 run 都会重建，它排在提示词前缀最前面，
 * 任何一个字变了，整段对话的提示词缓存都会失效。所以这里是「启动时的快照」并且写明会过时，
 * 和 Claude Code 的做法一样；模型需要最新状态时自己跑 git status。</p>
 */
public final class EnvironmentInfo {

    private static final long GIT_TIMEOUT_SECONDS = 2;
    private static final Map<Path, String> GIT_SNAPSHOTS = new ConcurrentHashMap<>();

    private EnvironmentInfo() {
    }

    /**
     * @param projectRoot 项目根目录，null 时不写这一行
     * @param model       「provider / model」，null 或空时不写这一行
     */
    public static String describe(Path projectRoot, String model) {
        StringBuilder sb = new StringBuilder();
        sb.append("- 操作系统: ").append(operatingSystem()).append('\n');
        sb.append("- execute_command 用 bash 执行\n");
        if (projectRoot != null) {
            Path root = projectRoot.toAbsolutePath().normalize();
            sb.append("- 项目根目录: ").append(root).append('\n');
            sb.append("- Git: ").append(GIT_SNAPSHOTS.computeIfAbsent(root, EnvironmentInfo::gitSnapshot)).append('\n');
        }
        if (model != null && !model.isBlank()) {
            sb.append("- 当前模型: ").append(model.trim()).append('\n');
        }
        return sb.toString().trim();
    }

    static String operatingSystem() {
        String name = System.getProperty("os.name", "unknown");
        String version = System.getProperty("os.version", "");
        String arch = System.getProperty("os.arch", "");
        String display = name.toLowerCase(Locale.ROOT).startsWith("mac") ? "macOS" : name;
        StringBuilder sb = new StringBuilder(display);
        if (!version.isBlank()) {
            sb.append(' ').append(version);
        }
        if (!arch.isBlank()) {
            sb.append(" (").append(arch).append(')');
        }
        if ("macOS".equals(display)) {
            sb.append("；BSD 版命令行工具，如 `sed -i ''`、`date -v`");
        }
        return sb.toString();
    }

    static String gitSnapshot(Path root) {
        if (!"true".equals(runGit(root, "rev-parse", "--is-inside-work-tree"))) {
            return "不是 git 仓库，或本机没有 git";
        }
        // symbolic-ref 在还没有任何提交的新仓库里也能拿到分支名；rev-parse --abbrev-ref HEAD 那时会失败
        String branch = runGit(root, "symbolic-ref", "--short", "-q", "HEAD");
        if (branch == null) {
            String commit = runGit(root, "rev-parse", "--short", "HEAD");
            branch = commit == null ? "detached HEAD" : "detached HEAD（" + commit + "）";
        }
        String status = runGit(root, "status", "--porcelain");
        String changes;
        if (status == null) {
            changes = "改动情况未知";
        } else {
            // 未跟踪的单独数：一个新目录在 porcelain 里只占一行，和「改了多少文件」混在一起会让人以为改动很多
            long untracked = status.lines().filter(line -> line.startsWith("??")).count();
            long modified = status.lines().filter(line -> !line.isBlank() && !line.startsWith("??")).count();
            if (modified == 0 && untracked == 0) {
                changes = "工作区干净";
            } else {
                List<String> parts = new ArrayList<>();
                if (modified > 0) {
                    parts.add(modified + " 个已跟踪文件有未提交的改动");
                }
                if (untracked > 0) {
                    parts.add(untracked + " 个未跟踪的文件或目录");
                }
                changes = String.join("，", parts);
            }
        }
        return "分支 " + branch + "，" + changes + "（会话开始时的快照，之后不会更新；需要最新状态时自己跑 git status）";
    }

    /** 成功返回去掉首尾空白的输出，失败、超时或非零退出返回 null。 */
    private static String runGit(Path root, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", root.toString()));
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        // 只读查询不抢 index.lock：用户或别的进程同时在跑 git 时不和它们打架
        pb.environment().put("GIT_OPTIONAL_LOCKS", "0");
        Process process = null;
        try {
            process = pb.start();
            process.getOutputStream().close();
            // 边跑边读：改动多的仓库 status 输出能超过管道缓冲，不读的话 git 会卡住直到超时
            InputStream in = process.getInputStream();
            CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> {
                try (in) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    return null;
                }
            });
            if (!process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return null;
            }
            String text = output.get(1, TimeUnit.SECONDS);
            return process.exitValue() == 0 && text != null ? text.trim() : null;
        } catch (IOException | ExecutionException | TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}

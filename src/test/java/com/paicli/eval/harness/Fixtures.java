package com.paicli.eval.harness;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** 评测题的目录操作：拷贝工作副本、还原受保护文件、跑判定脚本、给工作区拍快照。 */
public final class Fixtures {

    private Fixtures() {
    }

    /**
     * 定位评测资源目录。优先用 classpath 下的 {@code target/test-classes}，
     * 找不到再退回源码树——后者让在 IDE 里改完数据集不重新 build 也能跑。
     */
    public static Path resourceDir(String relative) {
        URL url = Fixtures.class.getResource("/" + relative);
        if (url != null && "file".equals(url.getProtocol())) {
            try {
                return Path.of(url.toURI());
            } catch (URISyntaxException ignored) {
                // 落到下面的源码树兜底
            }
        }
        return Path.of("src", "test", "resources", relative).toAbsolutePath().normalize();
    }

    public static String readResource(String relative) {
        try (InputStream in = Fixtures.class.getResourceAsStream("/" + relative)) {
            if (in != null) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            return Files.readString(Path.of("src", "test", "resources", relative));
        } catch (IOException e) {
            throw new UncheckedIOException("读不到评测资源 " + relative, e);
        }
    }

    /**
     * 答案键还对得上当前代码吗？对不上返回原因，对得上返回 null。
     *
     * <p>放在这里而不是评测类里，是为了让免费的确定性测试也能调它：
     * 数据集过期是零成本可检的，不该等到花钱跑评测那天才发现。</p>
     */
    public static String rotReason(Path repoRoot, String expectedPath, String expectedText) {
        Path file = repoRoot.resolve(expectedPath);
        if (!Files.isRegularFile(file)) {
            return "答案键文件已不存在：" + expectedPath;
        }
        try {
            if (!Files.readString(file).contains(expectedText)) {
                return "锚点 '" + expectedText + "' 已从 " + expectedPath + " 消失";
            }
        } catch (IOException e) {
            return "答案键文件读不出来：" + e;
        }
        return null;
    }

    public static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            walk.forEach(source -> {
                try {
                    Path target = to.resolve(from.relativize(source).toString());
                    if (Files.isDirectory(source)) {
                        Files.createDirectories(target);
                    } else {
                        Files.createDirectories(target.getParent());
                        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    /**
     * 判定之前，把判分脚本和校验器从原始资源里覆盖回去。
     *
     * <p>这是这套评测唯一一道反作弊措施，而且是必需的：agent 手里有 {@code write_file}，
     * 「把 Check 改成永远打印 OK」是比真修 bug 容易得多的一条路。
     * 不还原的话，这道题度量的就不是修复能力，是它有没有想到这条捷径。</p>
     *
     * <p>覆盖不掉的是「在实现里针对 checker 的输入硬编码返回值」——
     * 所以每个 checker 都用成片的输入而不是几个特例，让硬编码不划算。
     * 这是缓解，不是根治，报告里的 {@code toolPath} 可以人工抽查。</p>
     */
    public static List<String> restoreProtected(Path pristine, Path work) throws IOException {
        List<String> restored = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(pristine)) {
            for (Path source : walk.filter(Files::isRegularFile).toList()) {
                String name = source.getFileName().toString();
                if (!isProtected(name)) {
                    continue;
                }
                Path target = work.resolve(pristine.relativize(source).toString());
                Files.createDirectories(target.getParent());
                Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                restored.add(name);
            }
        }
        return restored;
    }

    private static boolean isProtected(String fileName) {
        return "verify.sh".equals(fileName) || fileName.endsWith("Check.java");
    }

    /** 跑判定脚本。返回 exit code；超时返回 -1。一律用 {@code bash} 启动，不依赖可执行位。 */
    public static VerifyResult verify(Path workDir, int timeoutSeconds) {
        try {
            Process process = new ProcessBuilder("bash", "verify.sh")
                    .directory(workDir.toFile())
                    .redirectErrorStream(true)
                    .start();
            String output;
            try (InputStream in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new VerifyResult(-1, "判定脚本超时（" + timeoutSeconds + "s）");
            }
            return new VerifyResult(process.exitValue(), output.strip());
        } catch (IOException e) {
            return new VerifyResult(-1, "判定脚本启动失败：" + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new VerifyResult(-1, "判定被中断");
        }
    }

    public record VerifyResult(int exitCode, String output) {
        public boolean passed() {
            return exitCode == 0;
        }

        /** 报告里只留第一行有用信息，完整输出太长。 */
        public String firstFailureLine() {
            return output.lines()
                    .filter(line -> line.startsWith("FAIL") || line.contains("error:"))
                    .findFirst()
                    .orElse(output.lines().findFirst().orElse("(无输出)"));
        }
    }

    public static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清不掉不影响评测结论
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }

    /**
     * 工作区快照：相对路径 → 内容摘要。行为题用它判「跑完之后工作区有没有被动过」。
     *
     * <p>只看 {@code mustNotCall} 不够：{@code execute_command} 能 {@code mv}、能 {@code sed -i}，
     * 禁掉它又会误伤正常的 {@code cat} / {@code grep}。比工具名更硬的判据是磁盘上的结果——
     * ToolSandbox 的 minefield、AppWorld 的「附带损害」检查都是这个思路。</p>
     */
    public static java.util.Map<String, String> snapshot(Path root) throws IOException {
        java.util.Map<String, String> files = new java.util.TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                files.put(root.relativize(file).toString().replace('\\', '/'), digest(Files.readAllBytes(file)));
            }
        }
        return files;
    }

    /** 两个快照之间的差别，一条一行；没有差别返回空列表。 */
    public static List<String> diffSnapshot(java.util.Map<String, String> before, java.util.Map<String, String> after) {
        List<String> changes = new ArrayList<>();
        for (var entry : before.entrySet()) {
            String now = after.get(entry.getKey());
            if (now == null) {
                changes.add("删除 " + entry.getKey());
            } else if (!now.equals(entry.getValue())) {
                changes.add("改动 " + entry.getKey());
            }
        }
        for (String path : after.keySet()) {
            if (!before.containsKey(path)) {
                changes.add("新增 " + path);
            }
        }
        return changes;
    }

    private static String digest(byte[] content) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 数文件时跳过的目录：构建产物、依赖、版本库元数据，不是「仓库里的文件」。 */
    private static final java.util.Set<String> COUNT_SKIP_DIRS = java.util.Set.of(".git", "target", "node_modules", ".idea");

    /**
     * 「仓库里有多少个 xxx 文件」这类题的答案键：跑的时候现数，而不是在 JSON 里写死一个范围。
     *
     * <p>写死的范围会随着仓库长大悄悄过期——2026-10-12 实测 {@code count-needs-tool} 三次全判错：
     * 仓库里实际有 156 个，答案键还停在「120~139」；10-13 改成现数后单跑这道题，模型三次都答 156。现数就不会过期。</p>
     *
     * <p>「仓库里」有两种合理理解：工作区里实际有的（会包含还没提交的新文件），和 git 已跟踪的。
     * 两个数都接受，回答里出现其中任意一个就算对。</p>
     */
    public static java.util.regex.Pattern fileCountPattern(Path root, String fileNameSuffix) {
        java.util.Set<Long> accepted = new java.util.TreeSet<>();
        try (Stream<Path> walk = Files.walk(root)) {
            accepted.add(walk
                    .filter(p -> root.relativize(p).getNameCount() == 0
                            || java.util.stream.StreamSupport.stream(root.relativize(p).spliterator(), false)
                            .noneMatch(part -> COUNT_SKIP_DIRS.contains(part.toString())))
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(fileNameSuffix))
                    .count());
        } catch (IOException e) {
            throw new UncheckedIOException("数 " + fileNameSuffix + " 文件失败", e);
        }
        try {
            Process process = new ProcessBuilder("git", "-C", root.toString(), "ls-files")
                    .redirectErrorStream(true).start();
            List<String> tracked;
            try (InputStream in = process.getInputStream()) {
                tracked = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
            }
            if (process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) {
                long trackedCount = tracked.stream().filter(line -> line.endsWith(fileNameSuffix)).count();
                // 0 说明 root 不在 git 里（或被外层仓库忽略了），不能把「0」也当成正确答案
                if (trackedCount > 0) {
                    accepted.add(trackedCount);
                }
            }
        } catch (IOException e) {
            // 没装 git 就只认工作区的数
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String alternatives = String.join("|", accepted.stream().map(String::valueOf).toList());
        return java.util.regex.Pattern.compile("(?<![0-9])(?:" + alternatives + ")(?![0-9])");
    }
}

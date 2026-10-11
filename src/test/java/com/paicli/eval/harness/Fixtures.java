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

/** 修复题的目录操作：拷贝工作副本、还原受保护文件、跑判定脚本。 */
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
}

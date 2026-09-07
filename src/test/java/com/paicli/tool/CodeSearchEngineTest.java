package com.paicli.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 引擎级搜索测试：直接构造 CodeSearchRequest，绕开 ToolRegistry 的 JSON 层。
 *
 * 每个用例对 rg 和 Java 两条引擎跑同一组断言，保证"本机有没有 ripgrep"不改变搜索语义。
 * rg 不可用时对应参数集被 assume 跳过，而不是静默降级成第二次 Java 引擎测试。
 */
class CodeSearchEngineTest {

    private static final Set<String> EXCLUDED_DIRS = Set.of(
            ".git", ".paicli", "target", "node_modules", "dist", "build", "coverage", ".idea", ".gradle"
    );

    private static final boolean RG_AVAILABLE = detectRipgrep();

    static Stream<org.junit.jupiter.params.provider.Arguments> engines() {
        return Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(
                        "java", (CodeSearchEngine) new JavaCodeSearchEngine(EXCLUDED_DIRS)),
                org.junit.jupiter.params.provider.Arguments.of(
                        "rg", (CodeSearchEngine) new RipgrepCodeSearchEngine(EXCLUDED_DIRS))
        );
    }

    /**
     * 最基本的契约：命中要带正确的文件路径和行号。
     * 两个引擎跑同一组断言，路径格式必须一致（不带 ./ 前缀）。
     */
    @ParameterizedTest(name = "engine={0}")
    @MethodSource("engines")
    void findsLiteralMatchWithFileAndLineNumber(String label, CodeSearchEngine engine, @TempDir Path root) throws Exception {
        assumeEngineUsable(label);
        write(root, "src/UserService.java", """
                class UserService {
                  User getUserById(String id) {
                    return repository.findById(id);
                  }
                }""");

        CodeSearchResult result = engine.search(request(root).query("getUserById").build());

        assertEquals(label, result.engine());
        assertEquals(1, result.matches().size());
        assertEquals("src/UserService.java", result.matches().get(0).file());
        assertEquals(2, result.matches().get(0).lineNumber());
    }

    /**
     * regex 开关生效：a.b 作为字面量只命中 a.b，开正则时 . 变元字符也命中 axb。
     */
    @ParameterizedTest(name = "engine={0}")
    @MethodSource("engines")
    void treatsPatternAsLiteralWhenRegexIsFalse(String label, CodeSearchEngine engine, @TempDir Path root) throws Exception {
        assumeEngineUsable(label);
        write(root, "a.txt", "value = a.b\nvalue = axb\n");

        // "a.b" 作为字面量只应命中第 1 行；作为正则会同时命中 axb
        CodeSearchResult literal = engine.search(request(root).query("a.b").regex(false).build());
        CodeSearchResult regex = engine.search(request(root).query("a.b").regex(true).build());

        assertEquals(List.of(1), lineNumbers(literal), "regex=false 必须按字面量匹配");
        assertEquals(List.of(1, 2), lineNumbers(regex), "regex=true 时 . 应作为元字符");
    }

    /**
     * 大小写敏感开关生效。
     */
    @ParameterizedTest(name = "engine={0}")
    @MethodSource("engines")
    void honoursCaseSensitivity(String label, CodeSearchEngine engine, @TempDir Path root) throws Exception {
        assumeEngineUsable(label);
        write(root, "a.txt", "Needle\nneedle\n");

        CodeSearchResult sensitive = engine.search(request(root).query("needle").caseSensitive(true).build());
        CodeSearchResult insensitive = engine.search(request(root).query("needle").caseSensitive(false).build());

        assertEquals(List.of(2), lineNumbers(sensitive));
        assertEquals(List.of(1, 2), lineNumbers(insensitive));
    }

    /**
     * 总命中数达到 max_results 时截断并标注 partial 及原因。
     */
    @ParameterizedTest(name = "engine={0}")
    @MethodSource("engines")
    void stopsAtMaxResultsAndReportsPartial(String label, CodeSearchEngine engine, @TempDir Path root) throws Exception {
        assumeEngineUsable(label);
        write(root, "many.txt", "needle\n".repeat(20));

        CodeSearchResult result = engine.search(request(root).query("needle").maxResults(5).headLimit(50).build());

        assertEquals(5, result.matches().size());
        assertTrue(result.partial(), "达到 max_results 必须置 partial");
        assertTrue(result.partialReason().contains("max_results=5"), result.partialReason());
    }

    /**
     * head_limit 是按文件计的，不是全局的。
     * 两个文件各 5 个命中、限 2 —— 每个文件各留 2 条，而不是总共 2 条。
     */
    @ParameterizedTest(name = "engine={0}")
    @MethodSource("engines")
    void stopsAtHeadLimitPerFileAndReportsPartial(String label, CodeSearchEngine engine, @TempDir Path root) throws Exception {
        assumeEngineUsable(label);
        write(root, "a.txt", "needle\n".repeat(5));
        write(root, "b.txt", "needle\n".repeat(5));

        CodeSearchResult result = engine.search(request(root).query("needle").maxResults(50).headLimit(2).build());

        assertEquals(2, countFor(result, "a.txt"), "单文件命中数必须被 head_limit 截断");
        assertEquals(2, countFor(result, "b.txt"), "head_limit 是按文件计的，不是全局的");
        assertTrue(result.partial());
        assertTrue(result.partialReason().contains("head_limit=2"), result.partialReason());
    }

    /**
     * glob 过滤只保留匹配的文件类型。
     */
    @ParameterizedTest(name = "engine={0}")
    @MethodSource("engines")
    void filtersByGlob(String label, CodeSearchEngine engine, @TempDir Path root) throws Exception {
        assumeEngineUsable(label);
        write(root, "src/App.java", "needle\n");
        write(root, "src/app.ts", "needle\n");

        CodeSearchResult result = engine.search(request(root).query("needle").glob("**/*.java").build());

        assertEquals(List.of("src/App.java"), files(result));
    }

    /**
     * node_modules、target 等依赖目录被跳过。
     */
    @ParameterizedTest(name = "engine={0}")
    @MethodSource("engines")
    void skipsExcludedDirectories(String label, CodeSearchEngine engine, @TempDir Path root) throws Exception {
        assumeEngineUsable(label);
        write(root, "src/App.java", "needle\n");
        write(root, "node_modules/pkg/Gen.java", "needle\n");
        write(root, "target/classes/Gen.java", "needle\n");

        CodeSearchResult result = engine.search(request(root).query("needle").build());

        assertEquals(List.of("src/App.java"), files(result));
    }

    /**
     * 上下文行必须归属正确的文件，不能串到别的文件上。
     */
    @ParameterizedTest(name = "engine={0}")
    @MethodSource("engines")
    void attachesContextLinesFromTheSameFileOnly(String label, CodeSearchEngine engine, @TempDir Path root) throws Exception {
        assumeEngineUsable(label);
        write(root, "a.txt", "before-a\nneedle\nafter-a\n");
        write(root, "b.txt", "before-b\nneedle\nafter-b\n");

        CodeSearchResult result = engine.search(
                request(root).query("needle").contextLines(1).maxResults(50).headLimit(50).build());

        assertEquals(2, result.matches().size());
        for (GrepMatch match : result.matches()) {
            String suffix = match.file().startsWith("a") ? "-a" : "-b";
            List<String> texts = match.context().stream().map(ContextLine::text).toList();
            assertEquals(3, texts.size(), match.file() + " 应带前后各 1 行上下文");
            assertTrue(texts.get(0).endsWith(suffix) && texts.get(2).endsWith(suffix),
                    match.file() + " 的上下文串进了别的文件: " + texts);
        }
    }

    /**
     * head_limit 触发后，被跳过文件的 context 事件仍会堆积，
     * 可能被挂到下一个文件的首个命中上。这是 rg 引擎独有的解析路径。
     */
    @Test
    void doesNotLeakContextAcrossFilesWhenHeadLimitTriggers(@TempDir Path root) throws Exception {
        assumeTrue(RG_AVAILABLE, "需要本机 ripgrep");
        write(root, "a.txt", "needle-a1\nneedle-a2\nneedle-a3\ntail-a\n");
        write(root, "b.txt", "head-b\nneedle-b1\ntail-b\n");

        CodeSearchResult result = new RipgrepCodeSearchEngine(EXCLUDED_DIRS).search(
                request(root).query("needle").contextLines(1).maxResults(50).headLimit(1).build());

        for (GrepMatch match : result.matches()) {
            String owner = match.file().substring(0, 1);
            for (ContextLine line : match.context()) {
                assertFalse(line.text().contains("-" + (owner.equals("a") ? "b" : "a")),
                        match.file() + " 的上下文包含了另一个文件的内容: " + line.text());
            }
        }
    }

    /**
     * rg 尊重 .gitignore，Java 回退不尊重。这是两条引擎唯一被接受的行为差异，
     * 用测试把它钉住，避免有人以为"搜不到 = 代码里没有"。
     */
    @Test
    void ripgrepSkipsGitignoredFilesButJavaFallbackDoesNot(@TempDir Path root) throws Exception {
        assumeTrue(RG_AVAILABLE, "需要本机 ripgrep");
        assumeTrue(gitInit(root), "需要本机 git 才能触发 rg 的 gitignore 规则");
        write(root, ".gitignore", "generated/\n");
        write(root, "src/App.java", "needle\n");
        write(root, "generated/Gen.java", "needle\n");

        CodeSearchResult rg = new RipgrepCodeSearchEngine(EXCLUDED_DIRS).search(request(root).query("needle").build());
        CodeSearchResult java = new JavaCodeSearchEngine(EXCLUDED_DIRS).search(request(root).query("needle").build());

        assertEquals(List.of("src/App.java"), files(rg), "rg 应跳过 .gitignore 命中的目录");
        assertEquals(List.of("generated/Gen.java", "src/App.java"), files(java),
                "Java 回退不解析 .gitignore，会多搜出来");
    }

    // ---------- helpers ----------

    private void assumeEngineUsable(String label) {
        assumeTrue(!"rg".equals(label) || RG_AVAILABLE, "需要本机 ripgrep");
    }

    private static List<Integer> lineNumbers(CodeSearchResult result) {
        return result.matches().stream().map(GrepMatch::lineNumber).sorted().toList();
    }

    private static List<String> files(CodeSearchResult result) {
        // 两条引擎的遍历顺序不同（rg 并行 / Java 深度优先），比较前必须排序
        return result.matches().stream().map(GrepMatch::file).distinct().sorted().toList();
    }

    private static long countFor(CodeSearchResult result, String file) {
        return result.matches().stream().filter(m -> m.file().equals(file)).count();
    }

    private static void write(Path root, String relative, String content) throws IOException {
        Path target = root.resolve(relative);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }

    private static RequestBuilder request(Path root) {
        return new RequestBuilder(root);
    }

    private static boolean detectRipgrep() {
        try {
            Process process = new ProcessBuilder("rg", "--version").start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    private static boolean gitInit(Path root) {
        try {
            Process process = new ProcessBuilder("git", "init", "-q").directory(root.toFile()).start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    private static final class RequestBuilder {
        private final Path root;
        private String query = "needle";
        private String glob;
        private boolean regex = false;
        private boolean caseSensitive = true;
        private int contextLines = 0;
        private int maxResults = 50;
        private int headLimit = 20;

        private RequestBuilder(Path root) {
            this.root = root;
        }

        RequestBuilder query(String query) { this.query = query; return this; }
        RequestBuilder glob(String glob) { this.glob = glob; return this; }
        RequestBuilder regex(boolean regex) { this.regex = regex; return this; }
        RequestBuilder caseSensitive(boolean caseSensitive) { this.caseSensitive = caseSensitive; return this; }
        RequestBuilder contextLines(int contextLines) { this.contextLines = contextLines; return this; }
        RequestBuilder maxResults(int maxResults) { this.maxResults = maxResults; return this; }
        RequestBuilder headLimit(int headLimit) { this.headLimit = headLimit; return this; }

        CodeSearchRequest build() {
            return new CodeSearchRequest(query, root, root, glob, regex, caseSensitive,
                    contextLines, maxResults, headLimit);
        }
    }
}

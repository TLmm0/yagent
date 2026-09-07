package com.paicli.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 代码检索的黄金集：既验证检索质量（命中确切行、输出不超预算、给出续读建议），
 * 也验证 ripgrep 与 Java 回退两个引擎对外行为一致。
 *
 * <p>历史教训：本类原先无条件设置 {@code paicli.search.disable.rg=true} 强制走 Java 引擎，
 * 于是 rg 那条路从未被黄金集覆盖过，路径前缀和跨文件上下文两个 bug 一直藏着。
 * 现在每个用例都对两个引擎各跑一遍，并断言输出头部的 {@code engine=} 确实是目标引擎——
 * 否则 rg 静默回退到 Java 时，测试会"通过"但什么都没测到。
 */
class CodeSearchGoldenSetTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_CHARS = 6_000;
    private static final String DISABLE_RG = "paicli.search.disable.rg";
    private static final Pattern HIT_LINE = Pattern.compile("^\\d+\\. (\\S+:\\d+)$", Pattern.MULTILINE);
    private static final boolean RG_AVAILABLE = detectRipgrep();

    /**
     * 黄金集主用例：每条真实问题都要命中确切行、输出不超预算、并给出续读建议。
     * 场景：5 个真实的代码库理解问题，在本仓库上跑 grep_code 再 read_file。
     * 两个引擎各跑一遍，并断言输出头部的 engine= 确实是目标引擎——rg 静默回退到 Java 时
     * 测试会"通过"却什么都没测到。
     */
    @ParameterizedTest(name = "engine={0}")
    @ValueSource(strings = {"java", "rg"})
    void grepThenReadGoldenSetStaysWithinBudgetAndFindsExpectedCode(String engine) throws Exception {
        assumeTrue(!"rg".equals(engine) || RG_AVAILABLE, "需要本机 ripgrep");

        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        ToolRegistry registry = newRegistry(projectRoot);
        List<GoldenCase> cases = loadGoldenSet();

        String previous = System.getProperty(DISABLE_RG);
        applyEngine(engine);
        try {
            for (GoldenCase goldenCase : cases) {
                Path expectedFile = projectRoot.resolve(goldenCase.expectedPath()).normalize();
                int expectedLine = lineContaining(expectedFile, goldenCase.expectedText());

                String grepResult = runGrep(registry, goldenCase);

                assertTrue(grepResult.contains("engine=" + engine),
                        () -> goldenCase.id() + " 实际用的不是 " + engine + " 引擎（静默回退会让本用例失去意义）。输出:\n"
                                + grepResult);
                assertTrue(grepResult.length() <= MAX_CHARS + 500,
                        () -> goldenCase.id() + " exceeded grep output budget: " + grepResult.length());
                // 用精确的 path:line 条目比对而不是 contains：后者对 "./src/X.java:12" 也会成立，
                // 正是这个宽松断言让路径前缀 bug 藏了下来。
                assertTrue(hitsOf(grepResult).contains(goldenCase.expectedPath() + ":" + expectedLine),
                        () -> goldenCase.id() + " did not locate expected line. Output:\n" + grepResult);
                assertTrue(grepResult.contains("suggested_reads"),
                        () -> goldenCase.id() + " should guide the Agent to read nearby lines");

                int offset = Math.max(1, expectedLine - 20);
                String readJson = """
                        {"path":"%s","offset":%d,"limit":80}
                        """.formatted(jsonEscape(goldenCase.expectedPath()), offset);
                String readResult = registry.executeTool("read_file", readJson);
                assertTrue(readResult.contains(goldenCase.expectedText()),
                        () -> goldenCase.id() + " did not read expected context. Output:\n" + readResult);
            }
        } finally {
            restoreSystemProperty(DISABLE_RG, previous);
        }
    }

    /**
     * 两个引擎必须给出完全相同的命中集合。
     *
     * <p>它们是同一个 {@code grep_code} 契约的两种实现，Agent 不该因为本机装没装 ripgrep
     * 就拿到不同格式的路径或不同数量的结果。
     */
    @Test
    void bothEnginesReportIdenticalHits() throws Exception {
        assumeTrue(RG_AVAILABLE, "需要本机 ripgrep 才能做双引擎对照");

        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        ToolRegistry registry = newRegistry(projectRoot);
        List<GoldenCase> cases = loadGoldenSet();

        String previous = System.getProperty(DISABLE_RG);
        try {
            for (GoldenCase goldenCase : cases) {
                applyEngine("java");
                List<String> javaHits = hitsOf(runGrep(registry, goldenCase));
                applyEngine("rg");
                List<String> rgHits = hitsOf(runGrep(registry, goldenCase));

                assertFalse(javaHits.isEmpty(), () -> goldenCase.id() + " Java 引擎没有任何命中");
                assertEquals(javaHits, rgHits,
                        () -> goldenCase.id() + " 两个引擎的命中不一致\njava=" + javaHits + "\n  rg=" + rgHits);
            }
        } finally {
            restoreSystemProperty(DISABLE_RG, previous);
        }
    }

    private static ToolRegistry newRegistry(Path projectRoot) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectRoot.toString());
        return registry;
    }

    /** 引擎选择在每次搜索时读系统属性，所以同一个 registry 可以来回切。 */
    private static void applyEngine(String engine) {
        if ("java".equals(engine)) {
            System.setProperty(DISABLE_RG, "true");
        } else {
            System.clearProperty(DISABLE_RG);
        }
    }

    private static String runGrep(ToolRegistry registry, GoldenCase goldenCase) {
        String grepJson = """
                {"pattern":"%s","glob":"%s","max_results":20,"head_limit":5,"max_chars":%d}
                """.formatted(jsonEscape(goldenCase.pattern()), jsonEscape(goldenCase.glob()), MAX_CHARS);
        return registry.executeTool("grep_code", grepJson);
    }

    /** 从 grep_code 输出里抽出 "N. path:line" 的命中列表，顺序敏感。 */
    private static List<String> hitsOf(String grepOutput) {
        List<String> hits = new ArrayList<>();
        Matcher matcher = HIT_LINE.matcher(grepOutput);
        while (matcher.find()) {
            hits.add(matcher.group(1));
        }
        return hits;
    }

    private List<GoldenCase> loadGoldenSet() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/code-search/golden-set.json")) {
            assertNotNull(in, "golden-set.json should be packaged as a test resource");
            List<GoldenCase> cases = MAPPER.readValue(in, new TypeReference<>() {});
            assertFalse(cases.isEmpty(), "golden set should contain at least one case");
            return cases;
        }
    }

    private int lineContaining(Path file, String text) throws Exception {
        List<String> lines = Files.readAllLines(file);
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(text)) {
                return i + 1;
            }
        }
        throw new AssertionError("Expected text not found in " + file + ": " + text);
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void restoreSystemProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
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

    private record GoldenCase(
            String id,
            String question,
            String pattern,
            String glob,
            String expectedPath,
            String expectedText
    ) {}
}

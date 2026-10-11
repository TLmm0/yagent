package com.paicli.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 命令输出超长时保留开头和结尾。
 *
 * <p>改动之前只留开头 8000 字符：mvn test 这类输出前面是几千行下载和编译日志，
 * 失败汇总和堆栈在最后，模型恰好看不到失败的是哪条，只剩一个非零退出码。</p>
 */
class CommandOutputHeadTailTest {

    private static final int HEAD = ToolRegistry.COMMAND_OUTPUT_HEAD_CHARS;
    private static final int TAIL = ToolRegistry.COMMAND_OUTPUT_TAIL_CHARS;

    @Test
    void shortOutputIsReturnedUnchanged() throws IOException {
        assertEquals("a\nb\nc\n", collect("a\nb\nc"));
    }

    /** 本次改动的理由：失败汇总在最后，必须留下来。 */
    @Test
    void failureSummaryAtTheEndSurvives() throws IOException {
        String noise = IntStream.rangeClosed(1, 3000)
                .mapToObj(i -> "[INFO] Downloading artifact-" + i + ".jar")
                .collect(Collectors.joining("\n"));
        String output = noise + "\n[ERROR] Tests run: 12, Failures: 1\n"
                + "[ERROR] OrderServiceTest.refund:42 expected: <100> but was: <0>\n"
                + "[INFO] BUILD FAILURE";

        String kept = collect(output);

        assertTrue(kept.startsWith("[INFO] Downloading artifact-1.jar\n"), "开头保留");
        assertTrue(kept.contains("OrderServiceTest.refund:42"), "失败的是哪条必须看得到");
        assertTrue(kept.endsWith("[INFO] BUILD FAILURE\n"));
        assertFalse(kept.contains("artifact-1500.jar"), "中间被省略");
    }

    @Test
    void saysHowMuchWasOmittedAndStaysWithinBudget() throws IOException {
        String output = numberedLines(5000);

        String kept = collect(output);

        long total = output.length() + 1;   // 每行补一个换行，最后一行也补
        assertTrue(kept.contains("完整输出共 " + total + " 字符"), excerpt(kept, HEAD - 200, HEAD + 300));
        assertTrue(kept.length() <= HEAD + TAIL + 200, "总长受限：" + kept.length());
    }

    @Test
    void cutsAtLineBoundaries() throws IOException {
        String kept = collect(numberedLines(5000));

        String[] parts = kept.split("\n\\.\\.\\.\\(中间省略 ", 2);
        assertEquals(2, parts.length, "应当有省略说明");
        assertTrue(parts[0].endsWith("\n"), "开头不留半行");
        String tailPart = parts[1].substring(parts[1].indexOf(")...\n\n") + ")...\n\n".length());
        assertTrue(tailPart.startsWith("line-"), "结尾从整行开始：" + excerpt(tailPart, 0, 20));
    }

    @Test
    void singleHugeLineIsCutByCharacters() throws IOException {
        String kept = collect("x".repeat(50_000));

        assertTrue(kept.contains("中间省略"));
        assertTrue(kept.length() <= HEAD + TAIL + 200);
    }

    /** 真起一个子进程：超长输出走的就是这条路径。 */
    @Test
    void executeCommandKeepsBothEnds(@TempDir Path tempDir) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("execute_command", "{\"command\":\"seq 1 3000\"}");

        assertTrue(result.startsWith("命令执行完成 (exit code: 0)\n1\n2\n3\n"), result.substring(0, 60));
        assertTrue(result.endsWith("2999\n3000\n"), "最后几行必须在");
        assertTrue(result.contains("中间省略"));
    }

    private static String collect(String output) throws IOException {
        return ToolRegistry.keepHeadAndTail(new BufferedReader(new StringReader(output)), HEAD, TAIL);
    }

    /** 断言失败时的提示片段；结果比预期短时也不能自己先抛越界。 */
    private static String excerpt(String text, int from, int to) {
        int start = Math.max(0, Math.min(from, text.length()));
        return text.substring(start, Math.max(start, Math.min(to, text.length())));
    }

    private static String numberedLines(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> String.format("line-%05d some build output", i))
                .collect(Collectors.joining("\n"));
    }
}

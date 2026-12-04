package com.paicli.render.inline;

import com.paicli.render.StatusInfo;
import com.paicli.util.AnsiStyle;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BottomStatusBarTest {

    /**
     * 状态行包含全部字段：模型、上下文、in/out、耗时等。
     */
    @Test
    void formatStatusLineIncludesAllFields() {
        StatusInfo info = StatusInfo.tokens("glm-5.1", 200_000L, 1200L, 1000L, 234L, 100L, "¥0.0123",
                true, 1500L, "running");
        String line = BottomStatusBar.formatFooterLine(info, 200);
        assertTrue(line.contains("running"), line);
        assertTrue(line.contains("glm-5.1"), line);
        assertTrue(line.contains("ctx"), line);
        assertTrue(line.contains("1%"), line);
        assertTrue(line.contains("1.2k/200.0k"), line);
        assertTrue(line.contains("(in 1.0k out 234 cache 100 | ¥0.0123 | 1.5s)"), line);
    }

    /**
     * ctx 段用的是上下文估算值，不是累计用量。
     * 两者语义不同：ctx 是还会带入下一轮的量，in/out 是最近一次调用的统计 —— 混用会误导。
     */
    @Test
    void contextSegmentUsesContextTokensNotUsageTotals() {
        StatusInfo info = StatusInfo.tokens("glm-5.1", 200_000L, 1200L, 51_000L, 2_000L, 0L,
                null, false, 0L, "idle");
        String line = BottomStatusBar.formatFooterLine(info, 200);

        assertTrue(line.contains("ctx"), line);
        assertTrue(line.contains("1.2k/200.0k"), line);
        assertTrue(line.contains("in 51.0k out 2.0k"), line);
        assertFalse(line.contains("53.0k/200.0k"), line);
    }

    /**
     * 状态行补齐到终端列宽。
     */
    @Test
    void formatStatusLinePadsToColumnWidth() {
        StatusInfo info = new StatusInfo("glm-5.1", 0L, 200_000L, false, 0L);
        String line = BottomStatusBar.formatStatusLine(info, 80);
        assertTrue(visible(line).length() == 80, "status line should fill the bar: " + visible(line).length());
    }

    /**
     * 超长时截断，不换行。
     * 状态行换行会把 JLine 的滚动区域算错。
     */
    @Test
    void formatStatusLineTruncatesWhenLong() {
        StatusInfo info = new StatusInfo("very-long-model-name-exceeding-cols",
                999_999L, 200_000L, true, 0L);
        String line = BottomStatusBar.formatStatusLine(info, 30);
        assertTrue(visible(line).length() == 30);
    }

    /**
     * 耗时为 0 时不显示该段，避免噪音。
     */
    @Test
    void formatStatusLineHidesElapsedWhenZero() {
        StatusInfo info = new StatusInfo("glm-5.1", 0L, 200_000L, false, 0L);
        String line = BottomStatusBar.formatFooterLine(info, 80);
        assertFalse(line.contains("ms"));
        assertFalse(line.contains("0s"));
    }

    /**
     * 毫秒级耗时也能正确格式化。
     */
    @Test
    void formatStatusLineHandlesMillisecondElapsed() {
        StatusInfo info = new StatusInfo("glm-5.1", 0L, 0L, false, 250L);
        String line = BottomStatusBar.formatFooterLine(info, 80);
        assertTrue(line.contains("250ms"), line);
    }

    /**
     * 页脚行同样受列宽约束。
     */
    @Test
    void footerLineFitsColumnWidth() {
        String line = BottomStatusBar.formatFooterLine(StatusInfo.idle("glm-5.1", 200_000L, false), 40);
        assertTrue(line.length() == 40, "footer should fill requested width: " + line.length());
        assertTrue(line.contains("glm-5.1"), line);
        String fallback = BottomStatusBar.formatFooterLine(StatusInfo.idle("", 200_000L, false), 40);
        assertTrue(fallback.contains("Auto Model"), fallback);
    }

    /**
     * 基础用量信息以括号分组，窄屏时整组自动折到下一行且底部不常驻显示工作目录。
     */
    @Test
    void statusLinesWrapParenthesizedMetricsToNextLineWhenNarrow() {
        StatusInfo info = StatusInfo.tokens("deepseek-v4-flash", 1_000_000L, 62_100L, 25_000L,
                26L, 3_200L, "¥0.0453", false, 1_400L, "idle");
        var wide = BottomStatusBar.formatStatusLines(info, 140);
        assertEquals(2, wide.size());
        assertTrue(wide.get(1).toString().contains("(in 25.0k out 26 cache 3.2k | ¥0.0453 | 1.4s)"), wide.get(1).toString());
        assertFalse(wide.get(1).toString().contains("IdeaProjects"), wide.get(1).toString());

        var narrow = BottomStatusBar.formatStatusLines(info, 75);
        assertEquals(3, narrow.size());
        assertFalse(narrow.get(1).toString().contains("(in "), narrow.get(1).toString());
        assertTrue(narrow.get(2).toString().trim().startsWith("(in 25.0k out 26 cache 3.2k | ¥0.0453 | 1.4s)"),
                narrow.get(2).toString());
    }

    /**
     * 运行中显示当前阶段（running / idle 等）。
     */
    @Test
    void activeStatusLineShowsPhase() {
        StatusInfo info = StatusInfo.active("glm-5.1", 200_000L, false, "plan")
                .withEnvironment("MCP 4/4", "Skill 2/2");
        String top = BottomStatusBar.formatStatusLine(info, 80);
        String bottom = BottomStatusBar.formatFooterLine(info, 80);
        assertTrue(top.contains("4 MCP servers"), top);
        assertTrue(top.contains("2 skills"), top);
        assertTrue(bottom.contains("plan"), bottom);
        assertTrue(bottom.contains("glm-5.1"), bottom);
    }

    /**
     * 状态行用 JLine 的 AttributedString 上色，而不是手写 ANSI 码。
     */
    @Test
    void statusLinesUseJLineAttributes() {
        StatusInfo info = new StatusInfo("glm-5.1", 0L, 200_000L, false, 0L);
        var lines = BottomStatusBar.formatStatusLines(info, 80);
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).toString().contains("YOLO"), "status row should show current mode");
        if (AnsiStyle.isEnabled()) {
            assertTrue(lines.get(1).toAnsi().contains("[2m"), "footer row should use subtle style");
        } else {
            assertFalse(lines.get(1).toAnsi().contains("\u001B["), "NO_COLOR should keep footer plain");
        }
    }

    /**
     * 关键字段有高亮区分。
     */
    @Test
    void statusLinesHighlightKeySegments() {
        StatusInfo info = StatusInfo.tokens("deepseek-v4-pro", 1_000_000L, 5200L, 16_100L,
                        437L, 14_300L, null, false, 0L, "idle")
                .withEnvironment("MCP 5/5", "Skill 5/5");
        var lines = BottomStatusBar.formatStatusLines(info, 140);
        String top = lines.get(0).toString();
        String footer = lines.get(1).toString();

        assertStyledWhenColorEnabled(lines.get(0), top, "YOLO");
        assertStyledWhenColorEnabled(lines.get(0), top, "5 MCP servers");
        assertStyledWhenColorEnabled(lines.get(0), top, "5 skills");
        assertStyledWhenColorEnabled(lines.get(1), footer, "deepseek-v4-pro");
        assertStyledWhenColorEnabled(lines.get(1), footer, "idle");
        assertStyledWhenColorEnabled(lines.get(1), footer, "ctx");
        assertStyledWhenColorEnabled(lines.get(1), footer, "in");
        assertStyledWhenColorEnabled(lines.get(1), footer, "cache");
    }

    /**
     * 还没 start 就 close 不出错。
     */
    @Test
    void closeBeforeStartIsSafe() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getSize()).thenReturn(new Size(80, 24));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        BottomStatusBar bar = new BottomStatusBar(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        bar.close();
        // 不应抛异常；不应输出 ANSI（因为 start 没调过）
        assertTrue(sink.toString(StandardCharsets.UTF_8).isEmpty());
    }

    /**
     * start 不能手写滚动区域控制序列。
     * 滚动区域由 JLine 的 Status 托管，手写会和它打架。
     */
    @Test
    void startDoesNotHandWriteScrollRegion() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getSize()).thenReturn(new Size(80, 24));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        BottomStatusBar bar = new BottomStatusBar(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        bar.start();
        try {
            String emitted = sink.toString(StandardCharsets.UTF_8);
            assertFalse(emitted.contains("[1;21r"), "dock setup must be delegated to JLine Status: " + emitted);
        } finally {
            bar.close();
        }
    }

    /**
     * start 之后 close 安全。
     */
    @Test
    void closeIsSafeAfterStart() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getSize()).thenReturn(new Size(80, 24));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        BottomStatusBar bar = new BottomStatusBar(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        bar.start();
        bar.close();
        // 不应抛异常；mock terminal 不创建真实 JLine Status。
        assertTrue(true);
    }

    /**
     * 输入生命周期之外调 flushNow 不产生输出。
     */
    @Test
    void flushNowDoesNotPrintOutsideInputLifecycle() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getSize()).thenReturn(new Size(80, 24));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        BottomStatusBar bar = new BottomStatusBar(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        bar.start();
        try {
            bar.update(StatusInfo.idle("glm-5.1", 200_000L, false));
            bar.flushNow();
            assertTrue(sink.toString(StandardCharsets.UTF_8).isEmpty());
        } finally {
            bar.close();
        }
    }

    /**
     * 输入生命周期里不手写状态行、也不清除回滚缓冲。
     * 清 scrollback 会把用户之前的对话记录抹掉，是不可逆的破坏。
     */
    @Test
    void inputLifecycleDoesNotHandWriteInlineStatusOrClearScrollback() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(80, 24));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        BottomStatusBar bar = new BottomStatusBar(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        bar.start();
        try {
            bar.update(StatusInfo.idle("glm-5.1", 200_000L, false));
            sink.reset();
            bar.prepareInputLine();
            String prepared = sink.toString(StandardCharsets.UTF_8);
            assertFalse(prepared.startsWith("\n\n"), "dock must not inject spacer rows under the prompt: " + prepared);
            assertFalse(prepared.contains(AnsiSeq.moveUp(3)), prepared);
            assertFalse(prepared.contains("[22;1H"), "prompt must stay in transcript flow: " + prepared);

            sink.reset();
            bar.finishInputLine();
            String finished = sink.toString(StandardCharsets.UTF_8);
            assertFalse(finished.contains(AnsiSeq.CLEAR_TO_EOS), finished);
            assertFalse(finished.contains("[22;1H"), "transcript scrolling is not manually forced anymore: " + finished);

            // 上面两条只看得见 sink；光标定位走的是 terminal.puts()，写进终端自己的 writer，
            // sink 里永远查不到。曾经就从这个缝里漏进来一次「输入前把光标绝对定位到 dock 上方」：
            // 屏幕没填满时（启动、/clear 后）光标被拽到底部，中间整段留白。
            assertFalse(Mockito.mockingDetails(terminal).getInvocations().stream()
                            .anyMatch(invocation -> invocation.getMethod().getName().equals("puts")
                                    && invocation.getArguments().length > 0
                                    && invocation.getArguments()[0] == InfoCmp.Capability.cursor_address),
                    "prompt must stay in transcript flow: no absolute cursor positioning before input");
        } finally {
            bar.close();
        }
    }

    private static String visible(String line) {
        return line;
    }

    private static void assertStyledWhenColorEnabled(org.jline.utils.AttributedString line, String plain, String segment) {
        int index = plain.indexOf(segment);
        assertTrue(index >= 0, "missing segment: " + segment + " in " + plain);
        if (AnsiStyle.isEnabled()) {
            assertNotEquals(AttributedStyle.DEFAULT, line.styleAt(index), segment + " should be styled");
        } else {
            assertEquals(AttributedStyle.DEFAULT, line.styleAt(index), segment + " should stay plain under NO_COLOR");
        }
    }
}

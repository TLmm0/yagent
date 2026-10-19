package com.paicli.render.inline;

import com.paicli.render.StatusInfo;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InlineActivityDisplayTest {

    /**
     * thinking 面板不把状态栏内容混进活动区。
     * 活动区会被反复清理重绘，状态栏混进去会被一起擦掉。
     */
    @Test
    void thinkingPanelKeepsStatusOutOfLiveArea() throws Exception {
        ByteArrayOutputStream terminalSink = new ByteArrayOutputStream();
        Terminal terminal = mockAnsiTerminal(terminalSink);
        BottomStatusBar statusBar = new BottomStatusBar(terminal,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        statusBar.start();
        statusBar.update(StatusInfo.tokens("glm-5.1", 200_000L, 1234L, 1234L, 567L, 0L,
                null, false, 3200L, "thinking"));

        try (InlineActivityDisplay display = new InlineActivityDisplay(terminal,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                statusBar)) {
            display.begin("Thinking");
            display.appendThinking("trying to read file");
            terminal.writer().flush();
        }

        String output = terminalSink.toString(StandardCharsets.UTF_8);
        assertFalse(output.contains("yagent"), "thinking panel should not duplicate status bar: " + output);
        assertFalse(output.contains("glm-5.1"), "thinking panel should not duplicate model status: " + output);
        assertFalse(output.contains("Auto Model"), "thinking panel should not duplicate footer cue: " + output);
        assertTrue(output.contains("Thinking"), "thinking panel should keep the spinner label: " + output);
        assertTrue(output.contains("Thinking... (esc to cancel,"),
                "thinking panel should keep a stable label and move the animation to the spinner: " + output);
        assertTrue(output.contains("| trying to read file") || output.contains("│ trying to read file"),
                "thinking panel should show quoted reasoning: " + output);
    }

    /**
     * 没有状态栏时省略状态头部。
     */
    @Test
    void thinkingPanelOmitsStatusHeaderWhenStatusBarMissing() throws Exception {
        ByteArrayOutputStream terminalSink = new ByteArrayOutputStream();
        Terminal terminal = mockAnsiTerminal(terminalSink);

        try (InlineActivityDisplay display = new InlineActivityDisplay(terminal,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8))) {
            display.begin("Thinking");
            terminal.writer().flush();
        }

        String output = terminalSink.toString(StandardCharsets.UTF_8);
        assertFalse(output.contains("yagent"),
                "without a status bar the activity panel should not invent a status row: " + output);
        assertTrue(output.contains("Thinking"), output);
    }

    /**
     * 空闲时刷新是空操作。
     */
    @Test
    void refreshIfActiveIsNoOpWhenIdle() throws Exception {
        ByteArrayOutputStream terminalSink = new ByteArrayOutputStream();
        Terminal terminal = mockAnsiTerminal(terminalSink);
        BottomStatusBar statusBar = new BottomStatusBar(terminal,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        statusBar.start();
        statusBar.update(StatusInfo.idle("glm-5.1", 200_000L, false));

        try (InlineActivityDisplay display = new InlineActivityDisplay(terminal,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                statusBar)) {
            // no begin() called, panel is idle
            display.refreshIfActive();
            terminal.writer().flush();
        }
        String output = terminalSink.toString(StandardCharsets.UTF_8);
        assertFalse(output.contains("yagent"),
                "idle activity display must not paint when status updates: " + output);
    }

    /**
     * 转圈显示期间别处写的输出留在它上面，转圈始终在最下面；收起后不留痕迹。
     * 以前活动区只在思考时用，那时没有别的输出；工具等待期间子 Agent 过程、diff 都会写屏，
     * 不先擦再重画的话，下一次擦除会从错的位置往上清，把刚写的内容抹掉。
     */
    @Test
    void outputWrittenAboveTheSpinnerSurvivesAndTheSpinnerStaysBelow() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        Terminal terminal = mockAnsiTerminal(sink);
        PrintStream out = new PrintStream(sink, true, StandardCharsets.UTF_8);

        try (InlineActivityDisplay display = new InlineActivityDisplay(terminal, out)) {
            out.print("before\n");
            display.begin("Running spawn_agent");
            display.writeAbove(() -> out.print("[explorer-1] list_dir src\n"));
            display.writeAbove(() -> out.print("[explorer-1] grep_code Agent\n"));

            List<String> during = VirtualScreen.replay(sink.toString(StandardCharsets.UTF_8)).lines();
            assertEquals("before", during.get(0), during.toString());
            assertEquals("[explorer-1] list_dir src", during.get(1), during.toString());
            assertEquals("[explorer-1] grep_code Agent", during.get(2), during.toString());
            assertEquals(4, during.size(), during.toString());
            assertTrue(during.get(3).contains("Running spawn_agent... (esc to cancel, "), during.toString());

            display.end();
        }

        List<String> after = VirtualScreen.replay(sink.toString(StandardCharsets.UTF_8)).lines();
        assertEquals(List.of("before", "[explorer-1] list_dir src", "[explorer-1] grep_code Agent"), after);
    }

    /** 审批框这类交互式输出期间转圈让开，结束后在它下面接着转。 */
    @Test
    void suspendedSpinnerStaysHiddenUntilResumed() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        Terminal terminal = mockAnsiTerminal(sink);
        PrintStream out = new PrintStream(sink, true, StandardCharsets.UTF_8);

        try (InlineActivityDisplay display = new InlineActivityDisplay(terminal, out)) {
            display.begin("Running write_file");
            display.suspend();
            display.updateLabel("Running write_file");
            out.print("? 允许写入 a.txt [y/n] y\n");

            List<String> whilePrompting = VirtualScreen.replay(sink.toString(StandardCharsets.UTF_8)).lines();
            assertEquals(List.of("? 允许写入 a.txt [y/n] y"), whilePrompting);

            display.resume();
            List<String> resumed = VirtualScreen.replay(sink.toString(StandardCharsets.UTF_8)).lines();
            assertEquals(2, resumed.size(), resumed.toString());
            assertTrue(resumed.get(1).contains("Running write_file..."), resumed.toString());
        }
    }

    /** 跑完一个工具只换 label，不重开计时，屏幕上仍然只有一行转圈。 */
    @Test
    void updateLabelRewritesTheSpinnerInPlace() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        Terminal terminal = mockAnsiTerminal(sink);
        PrintStream out = new PrintStream(sink, true, StandardCharsets.UTF_8);

        try (InlineActivityDisplay display = new InlineActivityDisplay(terminal, out)) {
            display.begin("Running web_search ×2, web_fetch");
            display.updateLabel("Running web_search");

            List<String> lines = VirtualScreen.replay(sink.toString(StandardCharsets.UTF_8)).lines();
            assertEquals(1, lines.size(), lines.toString());
            assertTrue(lines.get(0).contains("Running web_search... (esc to cancel, "), lines.toString());
        }
    }

    private static Terminal mockAnsiTerminal(ByteArrayOutputStream sink) {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        Mockito.when(terminal.getWidth()).thenReturn(120);
        Mockito.when(terminal.getHeight()).thenReturn(40);
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(sink, StandardCharsets.UTF_8), true);
        Mockito.when(terminal.writer()).thenReturn(writer);
        Mockito.when(terminal.encoding()).thenReturn(StandardCharsets.UTF_8);
        return terminal;
    }
}

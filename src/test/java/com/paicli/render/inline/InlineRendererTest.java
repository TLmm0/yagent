package com.paicli.render.inline;

import com.paicli.hitl.ApprovalRequest;
import com.paicli.hitl.ApprovalResult;
import com.paicli.llm.LlmClient;
import com.paicli.render.StatusInfo;
import org.jline.reader.LineReader;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InlineRendererTest {

    /**
     * 支持 ANSI 的终端才启用底部状态栏。
     */
    @Test
    void onAnsiTerminalEnablesStatusBar() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));

        InlineRenderer renderer = new InlineRenderer(terminal);
        try {
            assertTrue(renderer.hasStatusBar());
            renderer.start();
            renderer.updateStatus(StatusInfo.idle("glm-5.1", 200_000L, false));
        } finally {
            renderer.close();
        }
    }

    /**
     * 工具等待期间经 transcript 写的输出（子 Agent 过程、工具结果摘要）都留在转圈上面，转圈收起后不留痕迹。
     */
    @Test
    void toolWaitSpinnerStaysBelowTranscriptOutput() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        Mockito.when(terminal.writer()).thenReturn(
                new PrintWriter(new OutputStreamWriter(sink, StandardCharsets.UTF_8), true));
        PrintStream out = new PrintStream(sink, true, StandardCharsets.UTF_8);

        InlineRenderer renderer = new InlineRenderer(terminal, out);
        try {
            renderer.beginToolWait("Running spawn_agent");
            renderer.stream().print("[explorer-1] ");
            renderer.stream().println("list_dir src");
            renderer.stream().println("[explorer-1] read_file Agent.java");

            List<String> during = VirtualScreen.replay(sink.toString(StandardCharsets.UTF_8)).lines();
            assertEquals("[explorer-1] list_dir src", during.get(0), during.toString());
            assertEquals("[explorer-1] read_file Agent.java", during.get(1), during.toString());
            assertTrue(during.get(2).contains("Running spawn_agent..."), during.toString());

            renderer.endToolWait();
            assertEquals(List.of("[explorer-1] list_dir src", "[explorer-1] read_file Agent.java"),
                    VirtualScreen.replay(sink.toString(StandardCharsets.UTF_8)).lines());
        } finally {
            renderer.close();
        }
    }

    /**
     * 回到提示符时转圈必须已经收起：ESC 后这一轮被作废，卡住的工具线程没机会收起它，
     * 否则它会一直在输入行上重画。
     */
    @Test
    void returningToThePromptClearsAStaleSpinner() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        Mockito.when(terminal.writer()).thenReturn(
                new PrintWriter(new OutputStreamWriter(sink, StandardCharsets.UTF_8), true));
        PrintStream out = new PrintStream(sink, true, StandardCharsets.UTF_8);

        InlineRenderer renderer = new InlineRenderer(terminal, out);
        try {
            renderer.beginToolWait("Running web_fetch");
            renderer.beforeInput();

            String afterPrompt = sink.toString(StandardCharsets.UTF_8);
            assertFalse(VirtualScreen.replay(afterPrompt).lines().stream()
                    .anyMatch(line -> line.contains("Running web_fetch")), afterPrompt);
            // 卡住的线程后来才跑完，不能把转圈重新画出来
            renderer.updateToolWait("Running web_fetch");
            assertFalse(VirtualScreen.replay(sink.toString(StandardCharsets.UTF_8)).lines().stream()
                    .anyMatch(line -> line.contains("Running web_fetch")));
        } finally {
            renderer.close();
        }
    }

    /**
     * 终端过小时自动关闭状态栏。
     * 窄小终端上状态栏会挤掉正文，不如不显示。
     */
    @Test
    void onSmallTerminalDisablesStatusBar() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(40, 4));

        InlineRenderer renderer = new InlineRenderer(terminal);
        try {
            assertFalse(renderer.hasStatusBar());
            // updateStatus should still not throw
            renderer.start();
            renderer.updateStatus(StatusInfo.idle("glm-5.1", 200_000L, false));
        } finally {
            renderer.close();
        }
    }

    /**
     * 没有 LineReader 接管时，stream() 直接返回 System.out。
     */
    @Test
    void streamReturnsSystemOut() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));

        InlineRenderer renderer = new InlineRenderer(terminal);
        try {
            assertNotNull(renderer.stream());
        } finally {
            renderer.close();
        }
    }

    /**
     * LineReader 正在 readLine 时，输出必须走 printAbove。
     * 直接写 stdout 会和输入行抢光标，把提示符冲乱。
     */
    @Test
    void streamUsesPrintAboveWhenLineReaderIsReading() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        LineReader lineReader = Mockito.mock(LineReader.class);
        Mockito.when(lineReader.isReading()).thenReturn(true);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.bindLineReader(lineReader);
            renderer.beginTurn();
            renderer.stream().println("异步通知");

            Mockito.verify(lineReader).printAbove("异步通知\n");
            assertFalse(sink.toString(StandardCharsets.UTF_8).contains("异步通知"));
        } finally {
            renderer.close();
        }
    }

    /**
     * 流式代码块在 printAbove 路径下也要折叠成标题行。
     */
    @Test
    void streamedCodeBlockUsesCollapsedHeaderWithPrintAbove() {
        // 测的是折叠机制，夹具只有两三行；不压阈值就走不进折叠路径。
        System.setProperty(FoldPolicy.PROPERTY, "0");
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        LineReader lineReader = Mockito.mock(LineReader.class);
        Mockito.when(lineReader.isReading()).thenReturn(true);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.bindLineReader(lineReader);
            renderer.beginTurn();
            renderer.stream().println("┌─ code: bash");
            renderer.stream().println("    echo hi");
            renderer.stream().println("└─ end");

            ArgumentCaptor<String> output = ArgumentCaptor.forClass(String.class);
            Mockito.verify(lineReader).printAbove(output.capture());
            String rendered = output.getValue();
            assertTrue(rendered.contains("⏵"), rendered);
            assertTrue(rendered.contains("code: bash"), rendered);
            assertTrue(rendered.contains("1 行"), rendered);
            assertFalse(rendered.contains("echo hi"), rendered);
            assertFalse(sink.toString(StandardCharsets.UTF_8).contains("echo hi"));
        } finally {
            renderer.close();
        }
    }

    /**
     * 提示符保持在 transcript 流里，不被重绘挤走。
     */
    @Test
    void inlineRendererKeepsPromptInTranscriptFlow() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(sink, StandardCharsets.UTF_8), true);
        Mockito.when(terminal.writer()).thenReturn(writer);
        Mockito.doAnswer(invocation -> {
            writer.flush();
            return null;
        }).when(terminal).flush();

        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.start();
            sink.reset();
            renderer.beforeInput();
            renderer.afterInput();

            String emitted = sink.toString(StandardCharsets.UTF_8);
            assertEquals("* ", renderer.inputPrompt());
            assertTrue(renderer.inputRightPrompt().contains("@path"));
            assertFalse(emitted.contains("[39;1H"), "LineReader should own the input row: " + emitted);
            assertFalse(emitted.contains("[37;1H"), "renderer should not force transcript cursor rows: " + emitted);
        } finally {
            renderer.close();
        }
    }

    /**
     * thinking 面板渲染推理内容，结束后能清理干净。
     * 只清自己刚打的那几行，不能用整屏刷新去覆盖上方的 transcript。
     */
    @Test
    void thinkingPanelRendersJLineActivityReasoningAndClears() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(sink, StandardCharsets.UTF_8), true);
        Mockito.when(terminal.writer()).thenReturn(writer);
        Mockito.doAnswer(invocation -> {
            writer.flush();
            return null;
        }).when(terminal).flush();

        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginThinking("Thinking");
            renderer.appendThinking("先分析用户输入\n再检查状态栏边界");

            String rendered = sink.toString(StandardCharsets.UTF_8);
            assertTrue(renderer.supportsThinkingPanel());
            assertTrue(rendered.contains("Thinking"), rendered);
            assertTrue(rendered.contains("先分析用户输入"), rendered);
            assertTrue(rendered.contains("再检查状态栏边界"), rendered);
            assertTrue(rendered.contains("|") || rendered.contains("│"),
                    "activity display should show live reasoning quote content: " + rendered);

            sink.reset();
            renderer.endThinking();
            String cleared = sink.toString(StandardCharsets.UTF_8);
            assertFalse(cleared.contains(AnsiSeq.CLEAR_TO_EOS),
                    "activity clearing must not clear to screen end and erase transcript scrollback: " + cleared);
        } finally {
            renderer.close();
        }
    }

    /**
     * 不可取消的工作不显示取消提示。
     * 别给用户一个按了没用的操作。
     */
    @Test
    void activityPanelOmitsCancelHintForNonCancelableWork() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(sink, StandardCharsets.UTF_8), true);
        Mockito.when(terminal.writer()).thenReturn(writer);
        Mockito.doAnswer(invocation -> {
            writer.flush();
            return null;
        }).when(terminal).flush();

        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginActivity("Compacting conversation", "正在整理早期对话并生成摘要");

            String rendered = sink.toString(StandardCharsets.UTF_8);
            assertTrue(renderer.supportsActivityPanel());
            assertTrue(rendered.contains("Compacting conversation"), rendered);
            assertTrue(rendered.contains("▰"), rendered);
            assertTrue(rendered.contains("▱"), rendered);
            assertTrue(rendered.contains("%"), rendered);
            assertTrue(rendered.contains("正在整理早期对话"), rendered);
            assertFalse(rendered.contains("esc to cancel"), rendered);
        } finally {
            renderer.endActivity();
            renderer.close();
        }
    }

    /**
     * 有确定进度的工作显示进度条和取消提示。
     */
    @Test
    void activityPanelShowsDeterminateProgressAndCancelHint() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(sink, StandardCharsets.UTF_8), true);
        Mockito.when(terminal.writer()).thenReturn(writer);
        Mockito.doAnswer(invocation -> {
            writer.flush();
            return null;
        }).when(terminal).flush();

        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginActivity("Better Harness", "正在准备审计", true);
            sink.reset();

            renderer.updateActivity("Session Evidence 审查完成", 2, 5);

            String rendered = sink.toString(StandardCharsets.UTF_8);
            assertTrue(rendered.contains("Better Harness"), rendered);
            assertTrue(rendered.contains("2/5"), rendered);
            assertTrue(rendered.contains("40%"), rendered);
            assertTrue(rendered.contains("Session Evidence"), rendered);
            assertTrue(rendered.contains("esc to cancel"), rendered);
        } finally {
            renderer.endActivity();
            renderer.close();
        }
    }

    /**
     * 折叠/展开最后一个工具块时，只重绘该块周围的 transcript。
     */
    @Test
    void toggleLastBlockRedrawsTranscriptAroundToolBlock() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 4));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginTurn();
            renderer.stream().println("before");
            renderer.appendToolCalls(List.of(tc("read_file", "{\"path\":\"README.md\"}")));
            renderer.stream().println("after");

            sink.reset();
            assertTrue(renderer.toggleLastBlock());

            String emitted = sink.toString(StandardCharsets.UTF_8);
            assertTrue(emitted.contains("before"), emitted);
            assertTrue(emitted.contains("README.md"), emitted);
            assertTrue(emitted.contains("after"), emitted);
            assertTrue(emitted.contains("collapse"), emitted);
            assertTrue(emitted.contains(AnsiSeq.CLEAR_TO_EOS), emitted);
        } finally {
            renderer.close();
        }
    }

    /**
     * 重复 close 不出错。
     * 关闭路径可能被 shutdown hook 和正常退出各调一次。
     */
    @Test
    void closeIsIdempotent() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));

        InlineRenderer renderer = new InlineRenderer(terminal);
        renderer.start();
        renderer.close();
        renderer.close();
    }

    /**
     * 审批提示委托给回退处理器。
     */
    @Test
    void promptApprovalDelegatesToFallback() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("dumb");

        InlineRenderer renderer = new InlineRenderer(terminal);
        try {
            // When run without TTY, fallback PlainRenderer reads from stdin.
            // Just verify the call doesn't throw and returns a non-null result.
            // Using `n` as the input is unreliable here, so we skip assertion on actual decision
            // and just verify the type contract by interrupting via empty stdin → reject.
            ApprovalRequest req = ApprovalRequest.of("write_file", "{}", "test");
            ApprovalResult result = renderer.promptApproval(req);
            assertNotNull(result);
        } finally {
            renderer.close();
        }
    }

    /**
     * 命令面板在无输入时返回 -1（表示未选择）。
     */
    @Test
    void openPaletteReturnsMinusOneOnNoInput() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("dumb");

        InlineRenderer renderer = new InlineRenderer(terminal);
        try {
            int idx = renderer.openPalette("title", java.util.List.of("a", "b"));
            assertEquals(-1, idx);
        } finally {
            renderer.close();
        }
    }

    private static LlmClient.ToolCall tc(String name, String args) {
        return new LlmClient.ToolCall(name + "-id", name, args);
    }

    /**
     * 流式输出的代码块默认折叠成可展开的标题行。
     * 长代码块会把对话流冲垮，默认折叠。
     */
    @Test
    void streamedCodeBlockCollapsesIntoFoldableHeader() {
        // 测的是折叠机制，夹具只有两三行；不压阈值就走不进折叠路径。
        System.setProperty(FoldPolicy.PROPERTY, "0");
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginTurn();
            // 模拟 TerminalMarkdownRenderer 输出的代码块（手写预渲染好的 markup）
            renderer.stream().println("┌─ code: java");
            renderer.stream().println("    public class Main {");
            renderer.stream().println("    }");
            renderer.stream().println("└─ end");

            String emitted = sink.toString(StandardCharsets.UTF_8);
            assertTrue(emitted.contains("⏵"), "应该出现折叠箭头: " + emitted);
            assertTrue(emitted.contains("code: java"), emitted);
            assertTrue(emitted.contains("2 行"), "应统计 body 行数: " + emitted);
            assertTrue(emitted.contains("ctrl+o"), emitted);
            // body 行不应直接显示在 delegate 上（被吞掉了）—— 验证：last occurrence 不包含 "public class"
            // 但因为 delegate.print(line) 还是会先写 body？让我们再确认：检查 final state。
            // 注意：进入代码块后 body 走 codeBodyLines 缓冲，不写 delegate；end 触发 move-up + clear-to-eos
            // 所以 emitted 里包含 ANSI 序列但**不**包含原 body 文本
            assertFalse(emitted.contains("public class Main {"),
                    "代码体应被折叠后不再可见: " + emitted);
        } finally {
            renderer.close();
        }
    }

    /**
     * 重绘时代码块能切换到展开态。
     */
    @Test
    void streamedCodeBlockTogglesToExpandedOnRedraw() {
        // 测的是折叠机制，夹具只有两三行；不压阈值就走不进折叠路径。
        System.setProperty(FoldPolicy.PROPERTY, "0");
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginTurn();
            renderer.stream().println("┌─ code: bash");
            renderer.stream().println("    echo hi");
            renderer.stream().println("└─ end");

            sink.reset();
            assertTrue(renderer.toggleLastBlock(), "代码块应可 toggle");

            String emitted = sink.toString(StandardCharsets.UTF_8);
            assertTrue(emitted.contains("echo hi"), "展开后应看到代码体: " + emitted);
            assertTrue(emitted.contains("┌─ code: bash"), emitted);
            assertTrue(emitted.contains("└─ end"), emitted);
            assertTrue(emitted.contains("⏷"), "展开态应显示 collapse 提示: " + emitted);
        } finally {
            renderer.close();
        }
    }

    /**
     * 非代码的流式文本照常直通输出，不受折叠逻辑影响。
     */
    @Test
    void nonCodeStreamingTextStillFlowsThrough() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginTurn();
            renderer.stream().println("普通段落 1");
            renderer.stream().println("普通段落 2");

            String emitted = sink.toString(StandardCharsets.UTF_8);
            assertTrue(emitted.contains("普通段落 1"), emitted);
            assertTrue(emitted.contains("普通段落 2"), emitted);
            // 不应出现折叠箭头
            assertFalse(emitted.contains("⏵"));
        } finally {
            renderer.close();
        }
    }

    @org.junit.jupiter.api.AfterEach
    void clearFoldOverride() {
        System.clearProperty(FoldPolicy.PROPERTY);
    }

    /**
     * 默认阈值下，短代码块原样铺开，不折。
     * 之前是无条件折叠，三行代码也要用户按一次 ctrl+o 才看得到。
     */
    @Test
    void shortCodeBlockIsNotFolded() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginTurn();
            renderer.stream().println("\u250c\u2500 code: java");
            renderer.stream().println("    public class Main {");
            renderer.stream().println("    }");
            renderer.stream().println("\u2514\u2500 end");

            String emitted = sink.toString(StandardCharsets.UTF_8);
            assertFalse(emitted.contains("ctrl+o"), "短代码块不该出现展开提示: " + emitted);
            assertTrue(emitted.contains("public class Main"), "代码应直接可见: " + emitted);
        } finally {
            renderer.close();
        }
    }

    /**
     * 不折叠的短代码块不能把 renderedRows 算多。
     *
     * <p>renderedRows 驱动 redrawTranscript() 的 moveUp(move)：算多了光标会往上跳过头，
     * 随后的 CLEAR_TO_EOS 把 transcript 上方的正常输出一起擦掉——症状是「输出乱七八糟」，
     * 而不是「少一行」。header 在进入代码块时已经计过一次，屏幕上那份被抹掉又原样重打，
     * 净占用不变，所以不能再计第二次。</p>
     */
    @Test
    void shortCodeBlockDoesNotDoubleCountRenderedRows() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginTurn();
            renderer.stream().println("\u250c\u2500 code: java");
            renderer.stream().println("    int a = 1;");
            renderer.stream().println("\u2514\u2500 end");

            // 4 行内容（header + 1 body + end + 这里没有额外行），transcript 条目数
            // 必须和实际打印的行数对得上，不能因为 header 被重复记账而虚高。
            assertEquals(3, renderer.transcriptSizeForTest(),
                    "header 只能入 transcript 一次");
        } finally {
            renderer.close();
        }
    }

    @Test
    void appendDiffRendersCollapsedSummaryAndExpandsOnToggle() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginTurn();
            renderer.appendDiff("src/Demo.java", null, "public class Demo {\n}\n");

            String collapsed = sink.toString(StandardCharsets.UTF_8);
            assertTrue(collapsed.contains("⏵"), collapsed);
            assertTrue(collapsed.contains("新建 src/Demo.java"), collapsed);
            assertTrue(collapsed.contains("+2 行"), collapsed);
            assertFalse(collapsed.contains("public class Demo"), collapsed);

            sink.reset();
            assertTrue(renderer.toggleLastBlock());
            String expanded = sink.toString(StandardCharsets.UTF_8);
            assertTrue(expanded.contains("+public class Demo {"), expanded);
            assertTrue(expanded.contains("\u001B[32m"), "展开的 diff 应带真实 ANSI 颜色码");
        } finally {
            renderer.close();
        }
    }

    @Test
    void collapseIntermediateOutputFoldsMultilineCommentaryBeforeTools() {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.getType()).thenReturn("xterm-256color");
        Mockito.when(terminal.getSize()).thenReturn(new Size(120, 40));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineRenderer renderer = new InlineRenderer(terminal,
                new PrintStream(sink, true, StandardCharsets.UTF_8));
        try {
            renderer.beginTurn();
            renderer.stream().println("● 我先分析一下项目结构和依赖：");
            renderer.stream().println("1. 检查 pom.xml");
            renderer.stream().println("2. 查看已有 Controller");
            renderer.collapseIntermediateOutput();

            assertEquals(1, renderer.transcriptSizeForTest());
            String emitted = sink.toString(StandardCharsets.UTF_8);
            assertTrue(emitted.contains("⏵ 💬 我先分析一下项目结构和依赖："), emitted);
            assertTrue(emitted.contains("3 行"), emitted);
        } finally {
            renderer.close();
        }
    }
}

package com.paicli.cli;

import com.paicli.harness.BetterHarnessRunner;
import com.paicli.llm.LlmClient;
import org.jline.reader.History;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainInputNormalizationTest {

    /**
     * 多行粘贴要保留换行结构，只把 CRLF 归一成 LF。
     * 场景：粘一段带编号的任务清单，不能被压成一行。
     */
    @Test
    void keepsMultilinePasteStructure() {
        String normalized = TerminalInput.prepareSeedBuffer("请把任务拆成可并行的 DAG:\n1. 读 pom.xml\r\n2. 列出 src/main/java");

        assertEquals("请把任务拆成可并行的 DAG:\n1. 读 pom.xml\n2. 列出 src/main/java", normalized);
    }

    /**
     * 单行输入原样通过，不做任何加工。
     */
    @Test
    void keepsSingleLineInputUntouched() {
        String normalized = TerminalInput.prepareSeedBuffer("帮我读取 pom.xml");

        assertEquals("帮我读取 pom.xml", normalized);
    }

    /**
     * 老式单 CR 换行也要归一成 LF，且不改变文本布局。
     * 场景：从旧 Mac 或某些编辑器粘过来的内容。
     */
    @Test
    void normalizesLegacyCarriageReturnsWithoutChangingTextLayout() {
        String normalized = TerminalInput.prepareSeedBuffer("第一行\r第二行\r\n第三行");

        assertEquals("第一行\n第二行\n第三行", normalized);
    }

    /**
     * 首屏提示只教用户按 Tab 补全，不铺陈具体命令。
     * 首屏是稀缺空间：命令细节留给补全和 palette，别把用户第一眼淹掉。
     */
    @Test
    void startupHintsKeepSlashCommandDetailsOutOfInitialScreen() {
        List<String> hints = StartupScreen.startupHints();

        assertTrue(hints.stream().anyMatch(hint -> hint.contains("输入 '/' 后按 Tab 补全命令")));
        assertTrue(hints.stream().noneMatch(hint -> hint.contains("/model")));
        assertTrue(hints.stream().noneMatch(hint -> hint.contains("/compact")));
        assertTrue(hints.stream().noneMatch(hint -> hint.contains("/skill list")));
    }

    /**
     * 启动 banner 用开放式排版：有 logo、版本号、上手提示，但没有右边框。
     * 右边框需要按终端宽度补空格对齐，窄终端会错位 —— 这条断言把这个设计决定钉死。
     */
    @Test
    void startupBannerUsesOpenLayoutWithoutRightBorder() {
        List<String> lines = StartupScreen.startupBannerLines();

        assertTrue(lines.stream().anyMatch(line -> line.contains("yagent")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("v16.1.0")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("██    ██")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("Tips for getting started")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("@path")));
        assertTrue(lines.stream().noneMatch(line -> line.contains("for shortcuts")));
        assertTrue(lines.stream().noneMatch(line -> line.contains("────────────────")));
        assertTrue(lines.stream().noneMatch(line -> line.endsWith("║")),
                "banner should not depend on a padded right border");
    }

    /**
     * 斜杠命令的尾部提示要能带出命令说明文本。
     */
    @Test
    void slashCommandTailTipsExposeCommandDescriptions() {
        var tips = SlashCommandCatalog.slashCommandTailTips();

        assertTrue(tips.containsKey("/model"));
        assertTrue(tips.get("/model").getMainDesc().get(0).toString().contains("查看当前模型"));
        assertTrue(tips.containsKey("/plan <任务内容>"));
    }

    /**
     * Better Harness 的进度事件格式化成 进度/总数 · 描述。
     */
    @Test
    void formatsBetterHarnessProgressForTerminalFeedback() {
        String progress = BetterHarnessCommand.formatBetterHarnessProgress(
                new BetterHarnessRunner.ProgressEvent(
                        BetterHarnessRunner.ProgressStage.ANALYZING,
                        "Session Evidence 审查完成",
                        2,
                        5));

        assertEquals("2/5 · Session Evidence 审查完成", progress);
    }

    /**
     * 报告要渲染成终端可读文本，而不是把 markdown 源码标记直接打出来。
     * 场景：# 标题、** 加粗、- 列表都要转成排版效果，原始标记不能出现在输出里。
     */
    @Test
    void rendersBetterHarnessMarkdownInsteadOfPrintingSourceMarkers() {
        String rendered = BetterHarnessCommand.renderBetterHarnessMarkdown("""
                # yagent Better Harness 报告

                ## 范围与限制
                - **会话证据**：仅包含脱敏元数据
                1. **BH-001**：补充验证记录
                """, 100);

        assertTrue(rendered.contains("yagent Better Harness 报告"), rendered);
        assertTrue(rendered.contains("范围与限制"), rendered);
        assertTrue(rendered.contains("- 会话证据：仅包含脱敏元数据"), rendered);
        assertTrue(rendered.contains("1. BH-001：补充验证记录"), rendered);
        assertFalse(rendered.contains("# yagent"), rendered);
        assertFalse(rendered.contains("## 范围"), rendered);
        assertFalse(rendered.contains("**"), rendered);
    }

    /**
     * 输入提示符默认不使用底部宽松模式，两种入参下都是 false。
     */
    @Test
    void promptDoesNotUseBottomSpaciousModeByDefault() {
        assertFalse(TerminalInput.defaultSpaciousPrompt(false));
        assertFalse(TerminalInput.defaultSpaciousPrompt(true));
    }

    /**
     * MCP 启动等待时长可通过系统属性调整。
     * 场景：终端冒烟测试时调短，避免每次都等满 8 秒默认值。
     */
    @Test
    void mcpStartupWaitCanBeTunedForTerminalSmoke() {
        String old = System.getProperty("paicli.mcp.startup.wait.seconds");
        try {
            System.setProperty("paicli.mcp.startup.wait.seconds", "2");

            assertEquals(Duration.ofSeconds(2), CliBootstrap.mcpStartupWait());
        } finally {
            restoreProperty("paicli.mcp.startup.wait.seconds", old);
        }
    }

    /**
     * 用户提交的内容要回显进 transcript，首尾空白被裁掉。
     * 并且结尾只有一个换行 —— 多一个会在对话流里留下空行。
     */
    @Test
    void submittedPromptIsRenderedBackIntoTranscript() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        TerminalInput.printSubmittedPrompt(new PrintStream(sink, true, StandardCharsets.UTF_8), "  项目入口在哪里？  ");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("项目入口在哪里？"), emitted);
        assertTrue(emitted.endsWith("\n"), emitted);
        assertFalse(emitted.endsWith("\n\n"), emitted);
    }

    /**
     * 单行输入回显后总共只有一个换行。
     */
    @Test
    void submittedSingleLinePromptDoesNotAddExtraBlankLine() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        TerminalInput.printSubmittedPrompt(new PrintStream(sink, true, StandardCharsets.UTF_8), "你好啊");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertEquals(1, emitted.chars().filter(ch -> ch == '\n').count(), emitted);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("你好啊"), emitted);
    }

    /**
     * 斜杠命令同样要回显，格式与普通输入一致。
     */
    @Test
    void submittedSlashCommandIsRenderedBackIntoTranscript() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        TerminalInput.printSubmittedInput(null, new PrintStream(sink, true, StandardCharsets.UTF_8), "/memory list");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("/memory list"), emitted);
        assertEquals(1, emitted.chars().filter(ch -> ch == '\n').count(), emitted);
    }

    /**
     * macOS 上必须强制 java.awt.headless=true。
     * 否则 JVM 可能弹出 Dock 图标或抢焦点，破坏纯终端体验。
     */
    @Test
    void configuresAwtHeadlessOnMac() {
        String oldOs = System.getProperty("os.name");
        String oldHeadless = System.getProperty("java.awt.headless");
        try {
            System.setProperty("os.name", "Mac OS X");
            System.clearProperty("java.awt.headless");

            CliBootstrap.configureAwtForCli();

            assertEquals("true", System.getProperty("java.awt.headless"));
        } finally {
            restoreProperty("os.name", oldOs);
            restoreProperty("java.awt.headless", oldHeadless);
        }
    }

    /**
     * 非 macOS 上不设置这个属性，保持系统默认。
     * 只在确实有问题的平台上打补丁，不搞一刀切。
     */
    @Test
    void doesNotForceAwtHeadlessOnNonMac() {
        String oldOs = System.getProperty("os.name");
        String oldHeadless = System.getProperty("java.awt.headless");
        try {
            System.setProperty("os.name", "Linux");
            System.clearProperty("java.awt.headless");

            CliBootstrap.configureAwtForCli();

            assertFalse(System.getProperties().containsKey("java.awt.headless"));
        } finally {
            restoreProperty("os.name", oldOs);
            restoreProperty("java.awt.headless", oldHeadless);
        }
    }

    /**
     * ESC 对应的清空缓冲区动作要把 LineReader 当前输入清干净。
     * 场景：输入到一半（含 @image: 引用）想放弃重来。
     */
    @Test
    void clearsCurrentInputBufferForEscWidget() throws Exception {
        LineReader lineReader = newLineReader();
        lineReader.getBuffer().write("@image:</tmp/shot.png> 这张图呢");

        LineReaderSetup.clearInputBuffer(lineReader);

        assertEquals("", lineReader.getBuffer().toString());
    }

    /**
     * 补全与 palette 的命令清单包含 /compact、/better-harness。
     * 反向断言：RAG 检索已下线，/index、/search、/graph 不应再出现。
     */
    @Test
    void slashCommandHintsCoverContextAndHarnessCommands() {
        List<String> commands = SlashCommandCatalog.slashCommandHints().stream()
                .map(SlashCommandCatalog.SlashCommandHint::display)
                .toList();

        assertTrue(commands.contains("/compact"));
        assertTrue(commands.contains("/openspec"));
        assertTrue(commands.contains("/superpowers"));
        assertTrue(commands.contains("/opsx:propose [任务或变更]"));
        assertTrue(commands.contains("/superpowers:write-plan [任务]"));
        assertTrue(commands.contains("/better-harness"));
        // RAG 检索已下线，这三个命令不应再出现在补全与 palette 里
        assertFalse(commands.contains("/index [路径]"));
        assertFalse(commands.contains("/search <查询>"));
        assertFalse(commands.contains("/graph <类名>"));
    }

    /**
     * 命令候选直接多列渲染，不出现 JLine 那句 do you wish 的确认提示。
     * 并且行数要少于命令总数，证明确实是多列紧凑排版而非一行一条。
     */
    @Test
    void slashCommandChoicesAreRenderedDirectlyWithoutJLineConfirmationText() {
        String choices = SlashCommandCatalog.formatSlashCommandChoices(120);

        assertTrue(choices.contains("/model glm-5.3"), choices);
        assertTrue(choices.contains("/model glm-5v-turbo"), choices);
        assertTrue(choices.contains("/model step"), choices);
        assertTrue(choices.contains("/model kimi"), choices);
        assertTrue(choices.contains("/model freellmapi"), choices);
        assertTrue(choices.contains("/model xfyun"), choices);
        assertTrue(choices.contains("/browser status"), choices);
        assertFalse(choices.contains("do you wish"), choices);
        assertTrue(choices.lines().count() < SlashCommandCatalog.slashCommandHints().size(),
                "choices should be compact multi-column output");
    }

    /**
     * 只有 system 消息的历史也能导出，且完整保留 system prompt 原文。
     * 用途：导出就是为了检查 prompt 到底发了什么，省略掉就失去意义。
     */
    @Test
    void exportIncludesSystemOnlyHistoryForPromptInspection() {
        List<LlmClient.Message> history = List.of(LlmClient.Message.system("system prompt"));

        assertTrue(SessionCommands.hasExportableMessages(history));
        assertEquals(1, SessionCommands.countExportedMessages(history));

        String markdown = SessionCommands.renderConversationExport(history, LocalDateTime.of(2026, 6, 10, 14, 17));

        assertTrue(markdown.contains("## System"), markdown);
        assertTrue(markdown.contains("system prompt"), markdown);
        assertFalse(markdown.contains("System prompt 已省略"), markdown);
    }

    /**
     * 导出 markdown 时代码围栏要安全嵌套。
     * 场景：工具参数和工具结果里本身含 ``` 围栏 —— 外层必须升级成 ```` 四个反引号，否则渲染会断裂。
     * 同时校验导出时间、System 段落、思考过程引用块、消息计数。
     */
    @Test
    void rendersConversationExportWithSafeCodeFences() {
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("system prompt"),
                LlmClient.Message.user("请读取代码"),
                LlmClient.Message.assistant(
                        "模型思考",
                        "准备调用工具",
                        List.of(new LlmClient.ToolCall("call_1",
                                "write_file",
                                "{\"path\":\"demo.md\",\"content\":\"```java\\nclass A {}\\n```\"}"))),
                LlmClient.Message.tool("call_1", "工具结果里也有围栏:\n```java\nclass B {}\n```")
        );

        String markdown = SessionCommands.renderConversationExport(history, LocalDateTime.of(2026, 6, 10, 14, 30));

        assertTrue(markdown.contains("**导出时间**: 2026-06-10 14:30"), markdown);
        assertTrue(markdown.contains("## System\n\nsystem prompt"), markdown);
        assertFalse(markdown.contains("System prompt 已省略"), markdown);
        assertTrue(markdown.contains("请读取代码"), markdown);
        assertTrue(markdown.contains("> **思考过程**"), markdown);
        assertTrue(markdown.contains("````json"), markdown);
        assertTrue(markdown.contains("\"content\" : \"```java\\nclass A {}\\n```\""), markdown);
        assertTrue(markdown.contains("````\n工具结果里也有围栏:"), markdown);
        assertTrue(markdown.contains("```java\nclass B {}\n```"), markdown);
        assertTrue(markdown.contains("\n````\n"), markdown);
        assertEquals(4, SessionCommands.countExportedMessages(history));
    }

    /**
     * 单独的 ESC 归类为取消意图。
     */
    @Test
    void classifiesStandaloneEscapeAsCancelIntent() {
        assertEquals(TerminalInput.EscapeSequenceType.STANDALONE_ESC, TerminalInput.classifyEscapeSequence(""));
    }

    /**
     * 方向键的 ESC 序列归类为控制序列，不是取消。
     * ESC[A/[B 是普通模式，ESCOA 是应用模式 —— 两种都要认。
     */
    @Test
    void classifiesArrowKeysAsControlSequences() {
        assertEquals(TerminalInput.EscapeSequenceType.CONTROL_SEQUENCE, TerminalInput.classifyEscapeSequence("[A"));
        assertEquals(TerminalInput.EscapeSequenceType.CONTROL_SEQUENCE, TerminalInput.classifyEscapeSequence("[B"));
        assertEquals(TerminalInput.EscapeSequenceType.CONTROL_SEQUENCE, TerminalInput.classifyEscapeSequence("OA"));
    }

    /**
     * 括号粘贴模式的 ESC 序列单独归类。
     */
    @Test
    void classifiesBracketedPasteSequenceSeparately() {
        assertEquals(TerminalInput.EscapeSequenceType.BRACKETED_PASTE, TerminalInput.classifyEscapeSequence("[200~hello"));
    }

    /**
     * 上方向键把最近一条历史预填进输入行。
     */
    @Test
    void upArrowPrefillsLatestHistoryEntry() throws Exception {
        LineReader lineReader = newLineReader();
        History history = lineReader.getHistory();
        history.add("第一条");
        history.add("最近一条");

        assertEquals("最近一条", TerminalInput.seedBufferForHistoryNavigation(lineReader, "[A"));
    }

    /**
     * 下方向键保持输入行为空（已经在最新位置，往下没有内容）。
     */
    @Test
    void downArrowKeepsPromptEmpty() throws Exception {
        LineReader lineReader = newLineReader();
        lineReader.getHistory().add("最近一条");

        assertEquals("", TerminalInput.seedBufferForHistoryNavigation(lineReader, "[B"));
    }

    /**
     * 只有裸 ESC（后续字节为空或 null）才判定为取消。
     */
    @Test
    void decideEscCancelTriggersOnStandaloneEsc() {
        // 单 ESC（escTail 为空）→ 取消
        assertTrue(CancelSupport.decideEscCancel(27, ""));
        assertTrue(CancelSupport.decideEscCancel(27, null));
    }

    /**
     * 方向键不能被误判成取消。
     * 这是 Plan 审阅交互的关键约束：用方向键浏览计划时不能把计划取消掉。
     */
    @Test
    void decideEscCancelIgnoresArrowKeyEscapeSequence() {
        // 上方向键 ESC[A → CONTROL_SEQUENCE，不取消
        assertFalse(CancelSupport.decideEscCancel(27, "[A"));
        // 下方向键
        assertFalse(CancelSupport.decideEscCancel(27, "[B"));
        // 应用模式方向键
        assertFalse(CancelSupport.decideEscCancel(27, "OA"));
    }

    /**
     * 括号粘贴序列不触发取消。
     */
    @Test
    void decideEscCancelIgnoresBracketedPaste() {
        assertFalse(CancelSupport.decideEscCancel(27, "[200~hello"));
    }

    /**
     * 首字节不是 ESC 时一律不取消，包括普通字符、0 和 -1（EOF）。
     */
    @Test
    void decideEscCancelIgnoresNonEscFirstByte() {
        // 普通字符不应触发
        assertFalse(CancelSupport.decideEscCancel((int) 'a', null));
        assertFalse(CancelSupport.decideEscCancel((int) '/', "cancel"));
        assertFalse(CancelSupport.decideEscCancel(0, null));
        assertFalse(CancelSupport.decideEscCancel(-1, null));
    }

    /**
     * terminal 为 null 时安全返回 false，不抛异常。
     * 降级路径：终端不可用时不该崩。
     */
    @Test
    void readEscCancelHandlesNullTerminalSafely() {
        assertFalse(CancelSupport.readEscCancel(null));
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static LineReader newLineReader() throws Exception {
        Terminal terminal = TerminalBuilder.builder()
                .dumb(true)
                .streams(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream())
                .build();

        DefaultHistory history = new DefaultHistory();
        return LineReaderBuilder.builder()
                .terminal(terminal)
                .history(history)
                .build();
    }
}

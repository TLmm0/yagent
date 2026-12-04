package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.agent.PlanModeRunner;
import com.paicli.agent.ReadOnlyExplorer;
import com.paicli.browser.BrowserConnector;
import com.paicli.browser.BrowserConnectivityCheck;
import com.paicli.browser.BrowserGuard;
import com.paicli.browser.BrowserSession;
import com.paicli.browser.SensitivePagePolicy;
import com.paicli.config.PaiCliConfig;
import com.paicli.hitl.HitlToolRegistry;
import com.paicli.hitl.RendererHitlHandler;
import com.paicli.hitl.SwitchableHitlHandler;
import com.paicli.hitl.TerminalHitlHandler;
import com.paicli.history.ConversationLedger;
import com.paicli.hook.HookRunner;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClientFactory;
import com.paicli.mcp.McpServerManager;
import com.paicli.mcp.mention.AtMentionExpander;
import com.paicli.render.Renderer;
import com.paicli.render.RendererFactory;
import com.paicli.render.StatusInfo;
import com.paicli.render.inline.InlineRenderer;
import com.paicli.runtime.task.DurableTaskManager;
import com.paicli.runtime.task.TaskCommandFormatter;
import com.paicli.skill.SkillRegistry;
import com.paicli.skill.SkillRuntime;
import com.paicli.skill.SkillStateStore;
import com.paicli.snapshot.SnapshotService;
import com.paicli.tool.ExpandedInput;
import com.paicli.tool.SubmittedInput;
import com.paicli.tui.TuiBootstrap;
import com.paicli.util.AnsiStyle;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 交互式 CLI 的一次会话：组装终端、渲染器、工具层、MCP、Skill、Agent，然后跑「读一行 → 斜杠命令或交给 Agent」的主循环。
 * 原来全部写在 {@code Main.main()} 里，组件都是局部变量，命令分支只能挤在同一个方法里；现在组件是字段，每个命令一个方法。
 */
final class InteractiveSession {

    private final Terminal terminal;
    private final PaiCliConfig config;
    /** 当前模型。{@code /model}、{@code /thinking} 会换掉它；子 Agent 和后台任务每次调用时从这里取，所以换完立即生效。 */
    private final AtomicReference<LlmClient> llmClientRef;
    private final TerminalHitlHandler terminalHitlHandler;
    private final SwitchableHitlHandler hitlHandler;
    private final HitlToolRegistry hitlToolRegistry;
    private final BrowserSession browserSession;
    private final BrowserConnectivityCheck browserConnectivityCheck;
    private final McpServerManager mcpServerManager;
    private final LineReader lineReader;
    private final Renderer renderer;
    private final PrintStream ui;
    private final AtMentionExpander mentionExpander;
    private final LocalPathMentionExpander localPathMentionExpander;
    private final Path home;
    private final SkillStateStore skillStateStore;
    private final SkillRegistry skillRegistry;
    private final Agent reactAgent;
    private final DurableTaskManager taskManager;
    private final WechatCliCommand.WechatRuntimeController wechatRuntime;

    private boolean spaciousPrompt;
    private boolean nextTaskUsePlanMode = false;
    /** /plan 的规划停在提问上时非空：下一条输入是回答，接着规划，而不是从头再来 */
    private PlanModeRunner.PendingClarification pendingPlan = null;

    /** 斜杠命令处理完之后主循环该做什么。 */
    private enum Next {
        /** 命令已处理完，回到提示符 */
        PROMPT,
        /** 把输入交给 Agent（普通输入，或带任务的 {@code /plan}） */
        RUN_AGENT,
        EXIT
    }

    static void run(Terminal terminal, PaiCliConfig config, LlmClient llmClient) {
        InteractiveSession session = new InteractiveSession(terminal, config, llmClient);
        if (session.launchLegacyTui()) {
            return;  // TUI 启动成功，不进入 CLI 循环
        }
        session.loop();
    }

    private InteractiveSession(Terminal terminal, PaiCliConfig config, LlmClient llmClient) {
        this.terminal = terminal;
        this.config = config;
        this.llmClientRef = new AtomicReference<>(llmClient);

        CliBootstrap.refreshTerminalColumns(terminal);
        // 任务执行期间会 enterRawMode() 监听 ESC，而 raw mode 保留 ISIG——此时按 Ctrl+C
        // 是 SIGINT 直接终止 JVM，那几处恢复属性的 finally 根本不会执行，
        // 用户的终端会被留在不回显、方向键失灵的状态。shutdown hook 是这条路径上
        // 唯一还会跑的代码，所以把恢复挂在这里。
        Attributes pristineAttributes = terminal.getAttributes();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                terminal.setAttributes(pristineAttributes);
            } catch (Exception ignored) {
                // 终端已经关掉或不可写，没有更好的兜底，也不该让退出因此失败
            }
        }, "paicli-terminal-restore"));
        terminalHitlHandler = new TerminalHitlHandler(false);
        hitlHandler = new SwitchableHitlHandler(terminalHitlHandler);
        hitlToolRegistry = new HitlToolRegistry(hitlHandler);
        browserSession = new BrowserSession();
        browserConnectivityCheck = new BrowserConnectivityCheck();
        hitlToolRegistry.setBrowserGuard(new BrowserGuard(browserSession, new SensitivePagePolicy()));
        mcpServerManager = new McpServerManager(hitlToolRegistry, Path.of("."));
        AtomicReference<SkillRegistry> skillRegistryRef = new AtomicReference<>();
        hitlToolRegistry.setBrowserConnector(new BrowserConnector() {
            @Override
            public String status() {
                return browserCommand("status");
            }

            @Override
            public String connectDefault() {
                return browserCommand("connect");
            }

            @Override
            public String disconnect() {
                return browserCommand("disconnect");
            }
        });

        lineReader = LineReaderBuilder.builder()
                .terminal(terminal)
                .history(new PaiCliHistory())
                .completer(new PaiCliCompleter(mcpServerManager::resourceCandidates,
                        () -> skillRegistryRef.get() == null ? List.of() : skillRegistryRef.get().allSkills()))
                .highlighter(new PaiCliHighlighter())
                .build();
        lineReader.option(LineReader.Option.BRACKETED_PASTE, true);
        lineReader.option(LineReader.Option.AUTO_LIST, true);
        lineReader.option(LineReader.Option.AUTO_MENU, true);
        LineReaderSetup.configureHistory(lineReader, Path.of(System.getProperty("user.home")));
        LineReaderSetup.configureSlashCommandHint(lineReader);
        LineReaderSetup.configureJLineInteractiveWidgets(lineReader);

        // JLine-first：启动输出、命令输出、Agent 流式内容都走同一条 Renderer.stream() 通道。
        // inline 首屏要挂到 LineReader 首次初始化回调里，避免在 readLine 接管屏幕前用裸输出抢光标。
        renderer = RendererFactory.create(RendererFactory.resolveMode(), terminal);
        RendererHitlHandler rendererHitl = new RendererHitlHandler(renderer, hitlHandler.isEnabled());
        hitlHandler.setDelegate(rendererHitl);
        if (renderer instanceof InlineRenderer inline) {
            inline.bindLineReader(lineReader);
        }
        ui = renderer.stream();

        String startupNote = "";
        boolean startupActivity = renderer.supportsActivityPanel();
        if (startupActivity) {
            renderer.beginActivity("Starting yagent", "正在初始化 MCP 服务与运行环境");
        }
        try {
            CliBootstrap.McpConfigBootstrapResult bootstrapResult = CliBootstrap.ensureDefaultMcpConfig(Path.of(System.getProperty("user.home")));
            if (!bootstrapResult.message().isBlank()) {
                startupNote = bootstrapResult.message();
            }
            mcpServerManager.loadConfiguredServers();
            ByteArrayOutputStream mcpStartupBuf = new ByteArrayOutputStream();
            try (PrintStream mcpOut = new PrintStream(mcpStartupBuf, true, StandardCharsets.UTF_8)) {
                mcpServerManager.startAll(mcpOut, CliBootstrap.mcpStartupWait());
            }
            String mcpNotice = mcpStartupBuf.toString(StandardCharsets.UTF_8).trim();
            if (!mcpNotice.isEmpty()) {
                startupNote = StartupScreen.appendStartupNote(startupNote, mcpNotice);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(mcpServerManager::close, "paicli-mcp-shutdown"));
        } catch (Exception e) {
            startupNote = StartupScreen.appendStartupNote(startupNote, "MCP 初始化失败: " + e.getMessage());
        } finally {
            if (startupActivity) {
                renderer.endActivity();
            }
        }
        mentionExpander = new AtMentionExpander(mcpServerManager);
        localPathMentionExpander = new LocalPathMentionExpander(Path.of("."));

        // === Skill 系统初始化 ===
        home = Path.of(System.getProperty("user.home"));
        List<String> skillWarnings = new ArrayList<>();
        SkillRuntime skills = SkillRuntime.load(home, Path.of(".").toAbsolutePath().normalize(), skillWarnings::add);
        for (String warning : skillWarnings) {
            startupNote = StartupScreen.appendStartupNote(startupNote, warning);
        }
        skillRegistry = skills.registry();
        skillStateStore = skillRegistry.stateStore();
        skillRegistryRef.set(skillRegistry);
        // 注入后 spawn_agent 才会出现在工具定义里；/plan 的规划阶段跑在同一个 Agent 上，也能用它做宽范围探索。
        ReadOnlyExplorer subAgentSpawner = new ReadOnlyExplorer(
                () -> ConfigCommands.resolveSubAgentClient(config, llmClientRef.get()), hitlToolRegistry);
        // 子 Agent 的中间过程仍然不进主 Agent 的 conversationHistory（交付物只有摘要），
        // 但在交互式路径下要让用户看见它转了几轮、调了哪些工具。走 Renderer.stream()
        // 而不是裸 System.out，否则会和 JLine 托管的滚动区域打架。
        subAgentSpawner.setOutputSupplier(renderer::stream);
        subAgentSpawner.setRenderer(renderer);
        hitlToolRegistry.setSubAgentSpawner(subAgentSpawner);

        // === Hook ===
        // 启动时读一次用户级和项目级 hooks.json，中途改了要重启才生效；装在 registry 上，主 Agent、子 Agent 共用。
        // 提示走 Renderer.stream()：工具执行期间触发的 hook 也在写，InlineRenderer 会把它写在活动区上方。
        HookRunner hookRunner = HookRunner.load(home, Path.of(".").toAbsolutePath().normalize());
        hookRunner.setNotifier(message -> renderer.stream().println(message));
        hitlToolRegistry.setHooks(hookRunner);
        String hookSummary = hookRunner.startupSummary();
        if (!hookSummary.isBlank()) {
            startupNote = StartupScreen.appendStartupNote(startupNote, hookSummary);
        }

        ConversationLedger conversationLedger;
        try {
            conversationLedger = ConversationLedger.openDefault(home);
        } catch (IOException e) {
            conversationLedger = ConversationLedger.disabled();
            startupNote = StartupScreen.appendStartupNote(
                    startupNote,
                    "原始会话账本初始化失败: " + e.getMessage());
        }

        reactAgent = new Agent(llmClient, hitlToolRegistry);
        reactAgent.setConversationLedger(conversationLedger);
        reactAgent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
        skills.attachTo(reactAgent, hitlToolRegistry);
        taskManager = openTaskManager(llmClientRef);
        taskManager.start();
        Runtime.getRuntime().addShutdownHook(new Thread(taskManager::close, "paicli-task-shutdown"));
        wechatRuntime = new WechatCliCommand.WechatRuntimeController(renderer);
        Runtime.getRuntime().addShutdownHook(new Thread(wechatRuntime::stop, "paicli-wechat-shutdown"));
        renderer.start();
        refreshStatus("idle");
        StartupScreen.StartupScreenInfo startupScreenInfo = StartupScreen.startupScreenInfo(llmClient, mcpServerManager, skillRegistry, startupNote);
        if (renderer instanceof InlineRenderer inline) {
            inline.installStartupScreen(StartupScreen.startupScreenLines(startupScreenInfo));
        } else {
            StartupScreen.printStartupScreen(ui, startupScreenInfo);
        }
    }

    private static DurableTaskManager openTaskManager(AtomicReference<LlmClient> llmClientRef) {
        try {
            return DurableTaskManager.openDefault(prompt -> ServeMode.runHeadlessTask(prompt, llmClientRef.get()));
        } catch (Exception e) {
            throw new IllegalStateException("后台任务管理器初始化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 旧 PAICLI_TUI=true 路径仍走 Lanterna 全屏 TUI（Day 5 后由 LanternaRenderer 接管）。
     *
     * @return true 表示 TUI 已接管并结束，不再进入 CLI 循环
     */
    private boolean launchLegacyTui() {
        if (!TuiBootstrap.shouldUseTui(terminal)) {
            return false;
        }
        try {
            TuiBootstrap.launch(config, llmClientRef.get(), reactAgent, hitlHandler);
            return true;
        } catch (Exception e) {
            hitlHandler.setDelegate(terminalHitlHandler);
            System.err.println("❌ TUI 启动失败，降级到 CLI: " + e.getMessage());
            e.printStackTrace();
            // 降级到 CLI 继续执行
            return false;
        }
    }

    private void loop() {
        reactAgent.setRenderer(renderer);
        reactAgent.setHitlEnabledSupplier(hitlHandler::isEnabled);
        reactAgent.getToolRegistry().setWriteFileObserver(
                (path, ba) -> renderer.appendDiff(path, ba[0], ba[1]));

        // Day 3：inline 模式绑 Ctrl+O 到 BlockRegistry.toggleLast 实现折叠块展开/收起
        spaciousPrompt = false;
        if (renderer instanceof InlineRenderer inline) {
            LineReaderSetup.bindCtrlOToFoldableBlocks(lineReader, inline);
        }
        spaciousPrompt = TerminalInput.defaultSpaciousPrompt(spaciousPrompt);
        LineReaderSetup.bindCtrlVToClipboardImage(lineReader);
        LineReaderSetup.bindEscToClearInput(lineReader);

        // 连击退出的中间态：上一次 readLine 是否已经收到过一次「空输入 + Ctrl+C」。
        // 用连击而不是一按就退，是因为 Ctrl+C 的肌肉记忆是「取消我正在做的事」；
        // 一下就杀掉会话会连带丢掉整段 conversationHistory，误触代价远高于多按一次。
        boolean exitArmed = false;

        while (true) {
            CliBootstrap.refreshTerminalColumns(terminal);
            TerminalInput.PromptInput promptInput;
            try {
                promptInput = TerminalInput.readPromptInput(terminal, lineReader, renderer,
                        nextTaskUsePlanMode, spaciousPrompt);
            } catch (UserInterruptException e) {
                TerminalInput.InterruptAction action = TerminalInput.classifyInterrupt(e.getPartialLine(), exitArmed);
                if (action == TerminalInput.InterruptAction.EXIT) {
                    break;  // 连续第二次 Ctrl+C，和 Ctrl+D 走同一条正常退出路径
                }
                exitArmed = action == TerminalInput.InterruptAction.ARM_EXIT;
                if (exitArmed) {
                    ui.println(AnsiStyle.subtle("(再按一次 Ctrl+C 退出，或输入 /exit)"));
                }
                continue;
            } catch (EndOfFileException e) {
                break;  // Ctrl+D 退出
            }
            // 只要成功读到一行（哪怕是空行），连击就断了
            exitArmed = false;
            if (renderer instanceof InlineRenderer inline) {
                inline.clearAcceptedInput(promptInput.text());
            }

            if (promptInput.canceled()) {
                if (nextTaskUsePlanMode) {
                    nextTaskUsePlanMode = false;
                    pendingPlan = null;
                    ui.println("↩️ 已取消计划模式，下一条任务直接执行。\n");
                }
                continue;
            }

            String input = promptInput.text().trim();

            if (input.isEmpty()) {
                continue;
            }

            CliCommandParser.ParsedCommand command = CliCommandParser.parse(input);
            boolean submittedInputRendered = false;
            if (command.type() != CliCommandParser.CommandType.NONE) {
                renderer.beginTurn();
                TerminalInput.printSubmittedInput(renderer, ui, input);
                submittedInputRendered = true;
            }
            Next next = handleCommand(command);
            if (next == Next.EXIT) {
                break;
            }
            if (next == Next.PROMPT) {
                continue;
            }
            // 带任务的 /plan：任务是命令参数，不是整行输入
            if (command.type() == CliCommandParser.CommandType.SWITCH_PLAN) {
                input = command.payload();
            }
            runAgentTurn(input, command, submittedInputRendered);
        }
        ui.println("\n👋 再见!");
        wechatRuntime.stop();
        renderer.close();
    }

    /** 每个 {@link CliCommandParser.CommandType} 一个分支；新增命令还要同步 {@link SlashCommandCatalog#slashCommandHints()}。 */
    private Next handleCommand(CliCommandParser.ParsedCommand command) {
        String payload = command.payload();
        switch (command.type()) {
            case NONE -> {
                return Next.RUN_AGENT;
            }
            case UNKNOWN_COMMAND -> {
                ui.println("❌ 未知命令: " + payload);
                SlashCommandCatalog.printSlashCommandHelp(ui);
            }
            case EXIT -> {
                return Next.EXIT;
            }
            case CANCEL -> ui.println("当前没有正在运行的任务。\n");
            case CLEAR -> clearConversation();
            case COMPACT -> compact();
            case HISTORY_CLEAR -> {
                LineReaderSetup.clearLineReaderHistory(lineReader);
                ui.println("🧹 输入历史已清空\n");
            }
            case INIT_PROJECT_MEMORY -> initProjectMemory(payload);
            case CONTEXT_STATUS -> {
                ui.println("📋 上下文状态：");
                ui.println(reactAgent.getContextStatus());
                ui.println();
            }
            case MEMORY_STATUS -> MemoryCommands.printStatus(ui, reactAgent.getMemoryManager());
            case MEMORY_LIST -> MemoryCommands.printList(ui, reactAgent.getMemoryManager());
            case MEMORY_SEARCH -> MemoryCommands.search(ui, reactAgent.getMemoryManager(), payload);
            case MEMORY_DELETE -> MemoryCommands.delete(ui, reactAgent.getMemoryManager(), payload);
            case MEMORY_CLEAR -> MemoryCommands.clear(ui, reactAgent.getMemoryManager());
            case MEMORY_SAVE -> MemoryCommands.save(ui, reactAgent.getMemoryManager(), payload);
            case SWITCH_PLAN -> {
                return switchPlan(payload);
            }
            case SWITCH_MODEL -> switchModel(payload);
            case SWITCH_THINKING -> switchThinking(payload);
            case SWITCH_HITL -> switchHitl(payload);
            case POLICY_STATUS -> InspectCommands.printPolicyStatus(ui, reactAgent);
            case HOOKS -> InspectCommands.printHooks(ui, hitlToolRegistry.hooks());
            case BUDGET -> ui.println(BudgetCommands.handleBudgetCommand(config, payload));
            case BALANCE -> ui.println(QuotaReporter.handleBalanceCommand(llmClientRef.get()));
            case CONFIG -> {
                if (payload == null || payload.isBlank()) {
                    ConfigCommands.handleConfigPalette(renderer, config, llmClientRef.get(), hitlHandler, skillRegistry);
                } else {
                    ui.println(ConfigCommands.handleConfigCommand(config, payload));
                    refreshStatus("idle");
                }
            }
            case AUDIT_TAIL -> InspectCommands.printAuditTail(ui, reactAgent, payload);
            case SNAPSHOT -> InspectCommands.printSnapshotCommand(ui, reactAgent.getToolRegistry().getSnapshotService(), payload);
            case RESTORE_SNAPSHOT -> InspectCommands.printRestoreCommand(ui, reactAgent.getToolRegistry().getSnapshotService(), payload);
            case MCP_LIST -> {
                ui.println(mcpServerManager.formatStatus());
                ui.println();
            }
            case MCP_RESTART -> {
                InspectCommands.printMcpCommandResult(ui, mcpServerManager.restart(payload));
                refreshStatus("idle");
            }
            case MCP_LOGS -> InspectCommands.printMcpCommandResult(ui, mcpServerManager.logs(payload));
            case MCP_DISABLE -> {
                InspectCommands.printMcpCommandResult(ui, mcpServerManager.disable(payload));
                refreshStatus("idle");
            }
            case MCP_ENABLE -> {
                InspectCommands.printMcpCommandResult(ui, mcpServerManager.enable(payload));
                refreshStatus("idle");
            }
            case MCP_RESOURCES -> InspectCommands.printMcpCommandResult(ui, mcpServerManager.resources(payload));
            case MCP_PROMPTS -> InspectCommands.printMcpCommandResult(ui, mcpServerManager.prompts(payload));
            case BROWSER -> InspectCommands.printMcpCommandResult(ui, browserCommand(payload));
            case WECHAT -> ui.println(WechatCliCommand.handleWechatCommand(payload, lineReader, renderer, ui, wechatRuntime));
            case TASK -> InspectCommands.printMcpCommandResult(ui, TaskCommandFormatter.handle(taskManager, payload));
            case SKILL_LIST -> ui.println(SkillCommandHandler.list(skillRegistry));
            case WORKFLOW -> {
                WorkflowCommands.Prepared workflow = WorkflowCommands.resolve(payload, skillRegistry);
                if (workflow.runnable()) return Next.RUN_AGENT;
                ui.println(workflow.message());
            }
            case SKILL_SHOW -> ui.println(SkillCommandHandler.show(skillRegistry, payload));
            case SKILL_ON -> {
                ui.println(SkillCommandHandler.enable(skillRegistry, skillStateStore, payload));
                refreshStatus("idle");
            }
            case SKILL_OFF -> {
                ui.println(SkillCommandHandler.disable(skillRegistry, skillStateStore, payload));
                refreshStatus("idle");
            }
            case SKILL_RELOAD -> {
                skillRegistry.reload();
                ui.println("🔄 已重新扫描 skill 目录");
                ui.println(SkillCommandHandler.startupSummary(skillRegistry));
                ui.println("✅ 下一轮 LLM 调用生效");
                refreshStatus("idle");
            }
            case BETTER_HARNESS -> BetterHarnessCommand.run(payload, terminal, renderer, ui,
                    llmClientRef.get(), reactAgent, skillRegistry,
                    () -> refreshStatus("harness"),
                    () -> refreshStatus("idle"));
            case EXPORT -> SessionCommands.handleExportCommand(ui, reactAgent);
            case RESUME -> {
                SessionCommands.handleResumeCommand(ui, reactAgent, home, payload);
                refreshStatus("idle");
            }
        }
        return Next.PROMPT;
    }

    private void refreshStatus(String mode) {
        renderer.updateStatus(statusInfo(mode));
    }

    private StatusInfo statusInfo(String mode) {
        return StartupScreen.statusInfo(reactAgent, mcpServerManager, skillRegistry, mode);
    }

    private String browserCommand(String payload) {
        return BrowserCommands.handleBrowserCommand(payload, browserSession, browserConnectivityCheck,
                mcpServerManager, hitlToolRegistry, hitlHandler);
    }

    private void clearConversation() {
        reactAgent.clearHistory();
        hitlHandler.clearApprovedAll();
        // 规划停在提问上时，问题已经随历史清掉，回答接不上了
        if (pendingPlan != null) {
            pendingPlan = null;
            nextTaskUsePlanMode = false;
        }
        refreshStatus("idle");
        ui.println("🗑️ 当前对话历史已清空，长期记忆保持不变\n");
    }

    private void compact() {
        refreshStatus("compacting");
        boolean activityPanel = renderer.supportsActivityPanel();
        if (activityPanel) {
            renderer.beginActivity("Compacting conversation", "正在整理早期对话并生成摘要");
        } else {
            ui.println("⏳ 压缩中，等一下下哦...\n");
        }
        Agent.CompactionResult result;
        try {
            result = reactAgent.compactHistoryNow();
        } finally {
            if (activityPanel) {
                renderer.endActivity();
            }
            refreshStatus("idle");
        }
        if (result.error() != null && !result.error().isBlank()) {
            ui.println("❌ 手动压缩失败: " + result.error() + "\n");
        } else if (result.compacted()) {
            ui.printf("📦 已手动压缩历史上下文: %,d -> %,d tokens%n%n",
                    result.beforeTokens(), result.afterTokens());
        } else {
            ui.println("📭 当前没有需要压缩的历史上下文\n");
        }
    }

    private void initProjectMemory(String payload) {
        boolean force = payload != null && payload.trim().equalsIgnoreCase("--force");
        if (payload != null && !payload.isBlank() && !force) {
            ui.println("❌ 未知 /init 参数: " + payload);
            ui.println("   用法: /init 或 /init --force\n");
            return;
        }
        try {
            ProjectMemoryInitializer.InitResult result = ProjectMemoryInitializer.initialize(
                    Path.of(reactAgent.getToolRegistry().getProjectPath()), force);
            if (result.written()) {
                ui.println("✅ " + result.message());
                ui.println("   路径: " + result.path());
                ui.println("   这份 PAI.md 会在后续 system prompt 的 Project Context 中注入。\n");
            } else {
                ui.println("ℹ️ " + result.message());
                ui.println("   路径: " + result.path() + "\n");
            }
        } catch (IOException e) {
            ui.println("❌ 生成 PAI.md 失败: " + e.getMessage() + "\n");
        }
    }

    private Next switchPlan(String payload) {
        // 重新敲 /plan 就是换个任务从头规划，之前停在提问上的那份不再接
        pendingPlan = null;
        if (payload == null || payload.isEmpty()) {
            nextTaskUsePlanMode = true;
            ui.println("📋 下一条任务将使用计划模式：先只读探索出计划，你批准后再执行。输入任务前按 ESC 可取消，这条任务结束后自动恢复直接执行。\n");
            return Next.PROMPT;
        }
        return Next.RUN_AGENT;
    }

    private void switchModel(String selection) {
        LlmClient llmClient = llmClientRef.get();
        if (selection == null || selection.isEmpty()) {
            ui.println("🤖 当前模型: " + llmClient.getModelName() + " (" + llmClient.getProviderName() + ")");
            ui.println("   GLM 明确模型：");
            ui.println("   /model glm-5.3       - 切换到 GLM-5.3");
            ui.println("   /model glm-5v-turbo  - 切换到 GLM-5V-Turbo 多模态");
            ui.println("   其它 provider 使用你配置里的具体模型：");
            ui.println("   /model deepseek      - 切换到 DeepSeek（读取配置模型）");
            ui.println("   /model step          - 切换到 StepFun（读取配置模型）");
            ui.println("   /model kimi          - 切换到 Kimi（读取配置模型）");
            ui.println("   /model freellmapi    - 切换到本地 FreeLLMAPI（读取配置模型）");
            ui.println("   /model xfyun         - 切换到讯飞星辰 MaaS（读取配置模型）");
            ui.println("   /model agnes         - 切换到 Agnes 2.0 Flash（读取配置模型）\n");
            return;
        }
        ConfigCommands.ModelSelection target = ConfigCommands.resolveModelSelection(selection);
        if (target.explicitModel()) {
            ConfigCommands.ensureProviderConfig(config, target.provider()).setModel(target.model());
        }
        LlmClient newClient = LlmClientFactory.create(target.provider(), config);
        if (newClient == null) {
            ui.println("❌ 切换失败：未配置 " + target.provider() + " 的 API Key\n");
            return;
        }
        llmClientRef.set(newClient);
        config.setDefaultProvider(target.provider());
        config.save();
        reactAgent.setLlmClient(newClient);
        ui.println("✅ 已切换到: " + newClient.getModelName() + " (" + newClient.getProviderName() + ")");
        ui.println("   上下文策略: " + reactAgent.getMemoryManager().getContextProfile().summary());
        ui.println("   对话上下文已保留，使用 /clear 可清空\n");
        refreshStatus("idle");
    }

    private void switchThinking(String payload) {
        if (ConfigCommands.parseThinkingLevel(payload) != null) {
            LlmClient before = llmClientRef.get();
            LlmClient after = ConfigCommands.applyThinkingLevel(config, before, payload);
            config.save();
            if (after != before) {
                llmClientRef.set(after);
                reactAgent.setLlmClient(after);
            }
        }
        ui.println(ConfigCommands.handleThinkingCommand(config, llmClientRef.get(), payload));
        refreshStatus("idle");
    }

    private void switchHitl(String payload) {
        if ("on".equals(payload)) {
            hitlHandler.setEnabled(true);
            ui.println("🔒 HITL 审批已启用：write_file / edit_file / execute_command / create_project 执行前将请求人工确认\n");
        } else if ("off".equals(payload)) {
            hitlHandler.setEnabled(false);
            hitlHandler.clearApprovedAll();
            ui.println("🔓 HITL 审批已关闭：危险操作将直接执行\n");
        } else {
            String status = hitlHandler.isEnabled() ? "启用" : "关闭";
            ui.println("🔒 HITL 当前状态：" + status);
            ui.println("   /hitl on  - 启用人工审批");
            ui.println("   /hitl off - 关闭人工审批\n");
        }
        refreshStatus("idle");
    }

    private void runAgentTurn(String input, CliCommandParser.ParsedCommand command, boolean submittedInputRendered) {
        // 这里是全仓库唯一"投喂内容 != 提交原文"的地方：展开发生在这一行之后，
        // 所以 submittedInput 必须在展开前捕获。两者类型不同，后面传反会编译失败。
        SubmittedInput submittedTurnInput = SubmittedInput.of(input);
        String submittedInput = input;
        input = mentionExpander.expand(input);
        input = localPathMentionExpander.expand(input);
        if (command.type() == CliCommandParser.CommandType.WORKFLOW) {
            input = WorkflowCommands.expand(submittedTurnInput, ExpandedInput.of(input)).text();
        }
        if (!(renderer instanceof InlineRenderer)) {
            ui.println();
        }
        if (!submittedInputRendered) {
            renderer.beginTurn();
            TerminalInput.printSubmittedInput(renderer, ui, submittedInput);
        }
        final String taskInput = input;
        Callable<String> runTask;
        String snapshotMode;
        PlanModeRunner planRunner;
        if (nextTaskUsePlanMode || command.type() == CliCommandParser.CommandType.SWITCH_PLAN) {
            snapshotMode = "plan";
            // 规划和执行都跑在 reactAgent 上：同一段对话、同一套安全阀，ESC 作废也是同一个 abandonInterruptedRun
            PlanModeRunner runner = new PlanModeRunner(
                    reactAgent, TerminalInput.createPlanReviewHandler(terminal, lineReader, ui), ui);
            // 上一次规划停在提问上：这条输入是回答，接着规划
            PlanModeRunner.PendingClarification resumeFrom = pendingPlan;
            runTask = () -> resumeFrom == null
                    ? runner.run(ExpandedInput.of(taskInput), submittedTurnInput)
                    : runner.resume(resumeFrom, ExpandedInput.of(taskInput), submittedTurnInput);
            planRunner = runner;
        } else {
            snapshotMode = "react";
            runTask = () -> reactAgent.run(ExpandedInput.of(taskInput), submittedTurnInput);
            planRunner = null;
        }
        SnapshotService snapshotService = reactAgent.getToolRegistry().getSnapshotService();
        refreshStatus(snapshotMode);
        String response = CancelSupport.runWithCancelSupport(terminal,
                ui,
                () -> snapshotService.runTurn(snapshotMode, taskInput, runTask::call),
                reactAgent::abandonInterruptedRun);
        if (!"react".equals(snapshotMode)) {
            refreshStatus("idle");
        }
        // 规划停在提问上时保持计划模式，等用户回答；其余情况这条任务结束就恢复直接执行
        pendingPlan = planRunner == null ? null : planRunner.pendingClarification();
        nextTaskUsePlanMode = pendingPlan != null;
        if (response != null && !response.isBlank()) {
            ui.println(response);
            if (pendingPlan != null) {
                ui.println(AnsiStyle.subtle("   直接输入回答；不想继续了就在输入前按 ESC 退出计划模式。"));
            }
            ui.println();
        }
        QuotaReporter.printRemainingQuota(ui, llmClientRef.get());
    }
}

package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmTraceLogger;
import com.paicli.context.TokenUsageFormatter;
import com.paicli.history.ConversationLedger;
import com.paicli.history.ConversationReplay;
import com.paicli.hook.HookPrompts;
import com.paicli.hook.HookResult;
import com.paicli.hook.HookRunner;
import com.paicli.lsp.LspDiagnosticReport;
import com.paicli.memory.ConversationHistoryCompactor;
import com.paicli.memory.ExplicitMemoryHints;
import com.paicli.memory.MemoryIndexSnapshot;
import com.paicli.memory.MemoryManager;
import com.paicli.prompt.EnvironmentInfo;
import com.paicli.prompt.PromptAssembler;
import com.paicli.prompt.PromptContext;
import com.paicli.prompt.PromptMode;
import com.paicli.prompt.ProjectMemoryLoader;
import com.paicli.render.PlainRenderer;
import com.paicli.render.Renderer;
import com.paicli.render.StatusInfo;
import com.paicli.runtime.CancellationContext;
import com.paicli.skill.SkillContextBuffer;
import com.paicli.skill.SkillIndexFormatter;
import com.paicli.skill.SkillRegistry;
import com.paicli.util.AnsiStyle;
import com.paicli.tool.ExpandedInput;
import com.paicli.tool.SubmittedInput;
import com.paicli.tool.ToolRegistry;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import com.paicli.tool.TurnToolPolicy;
import com.paicli.util.TerminalMarkdownRenderer;
import com.paicli.image.ImageReferenceParser;
import com.paicli.prompt.PromptRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Agent 核心类 - 实现 ReAct 循环
 */
public class Agent {
    private static final Logger log = LoggerFactory.getLogger(Agent.class);

    /**
     * 用户取消后以 user 身份追加的标记。不加的话，模型下一轮只看到一个没被回答的请求，
     * 分不清那是被用户叫停的，可能回头把它做完。
     */
    static final String INTERRUPT_MARKER =
            PromptRepository.loadBuiltinRequired("agent/interrupted.md");
    static final String INTERRUPT_MARKER_DURING_TOOLS =
            PromptRepository.loadBuiltinRequired("agent/interrupted-during-tools.md");
    /** 作废一轮时给没有结果的工具调用补的结果。线程还没退出，工具可能已经部分执行，不能说成「没执行」。 */
    static final String ABANDONED_TOOL_RESULT =
            PromptRepository.loadBuiltinRequired("agent/abandoned-tool-result.md");

    private LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final List<LlmClient.Message> conversationHistory;
    /**
     * 保护 conversationHistory 的写入。取消后旧的工作线程可能还卡在网络读取上没退出，
     * 它醒来后的写入不能落进下一轮的历史——那会让工具结果排到新问题后面，之后每次请求都 400。
     */
    private final Object historyLock = new Object();
    /** 每开始一轮、作废一轮或清空 / 替换历史时加一；线程记下的编号和它对不上，说明那一轮已作废。 */
    private long historyGeneration;
    /** 是否有一轮还没收尾：没正常返回，也没被作废。 */
    private boolean runInFlight;
    /** 当前线程所跑那一轮的编号；不在 run 里的线程（主线程的 /clear、/resume 等）为 null，写入不受限。 */
    private final ThreadLocal<Long> runGeneration = new ThreadLocal<>();
    private final MemoryManager memoryManager;
    /**
     * 这段对话里用户亲手提交的原文，从旧到新。浏览器登录态那条自动记忆只从这里找域名：
     * 历史里的 user 消息装着 @ 展开的文件正文和长期记忆的变化通知，里面的 URL 不是用户授权的站点。
     */
    private final List<String> submittedInputs = new CopyOnWriteArrayList<>();
    private final ConversationHistoryCompactor historyCompactor;
    private ConversationLedger conversationLedger = ConversationLedger.disabled();
    private Supplier<String> externalContextSupplier = () -> "";
    private SkillRegistry skillRegistry;
    private SkillContextBuffer skillContextBuffer;
    private Renderer renderer;
    private Supplier<Boolean> hitlEnabledSupplier = () -> false;
    private boolean returnFinalResponseWhenStreamed;
    /** 最近一次 run 收尾时交付的正文；被取消或调用失败时为 null。见 {@link #lastFinalContent()}。 */
    private String lastFinalContent;
    private final PromptAssembler promptAssembler = PromptAssembler.createDefault();
    /**
     * 下一次 run 开头要触发的 SessionStart 来源：构造时 startup，/clear 后 clear，/resume 后 resume，触发后置空。
     * 放到一段对话的第一条输入时才跑而不是构造时：hook 是入口在构造之后才装上的，
     * 这样三个入口（交互式、serve、微信）不用各自记得在哪个时机调用。
     */
    private volatile String pendingSessionStartSource = "startup";
    /**
     * SessionStart hook 给的上下文，已套好说明。一段对话内不变，拼进 system prompt：
     * system prompt 每次 run 都重建，内容不变就不会打掉提示词缓存；压缩时 system 不进摘要，也就不用重跑。
     */
    private volatile String sessionHookContext = "";

    public Agent(LlmClient llmClient) {
        this(llmClient, new ToolRegistry());
    }

    public Agent(LlmClient llmClient, ToolRegistry toolRegistry) {
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
        this.conversationHistory = new ArrayList<>();
        this.memoryManager = new MemoryManager(llmClient);
        this.historyCompactor = new ConversationHistoryCompactor(llmClient);
        this.toolRegistry.setContextProfile(memoryManager.getContextProfile());
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
        this.memoryManager.setProjectPath(this.toolRegistry.getProjectPath());
        this.toolRegistry.setMemoryWriter(memoryManager::saveFromTool);
        // 注入后 recall_memory 才出现在工具定义里：system prompt 注入的是记忆索引，
        // 模型判断某条相关时用这个工具取全文。
        this.toolRegistry.setMemoryRecaller(ToolRegistry.MemoryRecaller.of(
                memoryManager::recallTextByIds, memoryManager::recallTextByQuery));
        conversationHistory.add(LlmClient.Message.system(buildSystemPrompt("")));
    }

    /**
     * Attaches the append-only session ledger used by the CLI entry point. Existing
     * in-memory history is not replayed except for the current system prompt, because
     * callers attach the ledger immediately after constructing the Agent.
     */
    public void setConversationLedger(ConversationLedger conversationLedger) {
        ConversationLedger next = conversationLedger == null
                ? ConversationLedger.disabled()
                : conversationLedger;
        if (this.conversationLedger == next) {
            return;
        }
        this.conversationLedger = next;
        if (!conversationHistory.isEmpty()) {
            this.conversationLedger.appendMessage(
                    "react", "agent", "session_attach", conversationHistory.get(0));
        }
        // hook 的 stdin 里带 session_id / transcript_path，指向这份账本
        toolRegistry.hooks().bindSession(next.sessionId(), next.file());
    }

    public void setLlmClient(LlmClient llmClient) {
        this.llmClient = llmClient;
        this.memoryManager.setLlmClient(llmClient);
        this.historyCompactor.setLlmClient(llmClient);
        this.toolRegistry.setContextProfile(memoryManager.getContextProfile());
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
    }

    public void setExternalContextSupplier(Supplier<String> externalContextSupplier) {
        this.externalContextSupplier = externalContextSupplier == null ? () -> "" : externalContextSupplier;
    }

    public void setSkillRegistry(SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    public void setSkillContextBuffer(SkillContextBuffer skillContextBuffer) {
        this.skillContextBuffer = skillContextBuffer;
    }

    public void setRenderer(Renderer renderer) {
        this.renderer = renderer;
    }

    public void setReturnFinalResponseWhenStreamed(boolean returnFinalResponseWhenStreamed) {
        this.returnFinalResponseWhenStreamed = returnFinalResponseWhenStreamed;
    }

    /**
     * 最近一次 run 收尾时交付的正文，和是否流式打印过无关；被取消或调用失败时为 null。
     *
     * <p>plan 模式要靠它拿计划全文：交互式下正文已经流式打印，run 的返回值是空串；
     * 而翻 conversationHistory 找最后一条 assistant 也不可靠——这一轮失败时找到的会是上一轮的回答。</p>
     */
    public String lastFinalContent() {
        return lastFinalContent;
    }

    /**
     * 注入 HITL 启用状态的快照源，用于状态栏 / StatusInfo 显示。
     * Main 启动后用 {@code reactAgent.setHitlEnabledSupplier(hitlHandler::isEnabled)} 接进来。
     */
    public void setHitlEnabledSupplier(Supplier<Boolean> supplier) {
        this.hitlEnabledSupplier = supplier == null ? () -> false : supplier;
    }

    /**
     * 获取渲染器；首次调用时如果未设置，懒加载一个 {@link PlainRenderer} 兜底，
     * 保证旧调用方（构造 Agent 后没有 setRenderer 的代码、单测等）行为不变。
     */
    private Renderer renderer() {
        if (renderer == null) {
            renderer = new PlainRenderer();
        }
        return renderer;
    }

    /**
     * 一次 run 的工具范围。{@link #DEFAULT} 就是普通对话：工具不限。
     *
     * <p>plan 模式的规划阶段用它收窄成只读。白名单不从发给模型的工具定义里删：定义排在提示词前缀最前面，
     * 换一套列表，进出规划阶段时提示词缓存都会从开头整段失效。定义照发全量，由 {@link TurnToolPolicy}
     * 在调用时拒绝白名单外的工具，并把 {@code outOfScopeReason} 回给模型。</p>
     *
     * @param toolAllowlist 允许调用的工具名，{@code null} 表示不限。非空时这一轮按只读处理，收尾闸门换成只读版本
     * @param outOfScopeReason 模型调了白名单外的工具时回给它的说明：哪条限制、下一步该做什么
     * @param userPromptHooks 这一轮的输入是不是用户新提交的、要不要触发 UserPromptSubmit hook。
     *                        plan 模式批准执行的那一轮发的是内部指令，不是用户输入，关掉
     */
    public record RunScope(Set<String> toolAllowlist, String outOfScopeReason, boolean userPromptHooks) {
        public static final RunScope DEFAULT = new RunScope(null, null);

        public RunScope {
            toolAllowlist = toolAllowlist == null ? null : Set.copyOf(toolAllowlist);
        }

        public RunScope(Set<String> toolAllowlist, String outOfScopeReason) {
            this(toolAllowlist, outOfScopeReason, true);
        }

        public RunScope withoutUserPromptHooks() {
            return new RunScope(toolAllowlist, outOfScopeReason, false);
        }

        boolean restrictsTools() {
            return toolAllowlist != null;
        }
    }

    /**
     * 运行 Agent 循环
     */
    public String run(String userInput) {
        SubmittedInput submitted = SubmittedInput.of(userInput);
        return run(ExpandedInput.sameAs(submitted), submitted);
    }

    /**
     * Runs with expanded delivery content while deriving tool authority only from
     * the text the user actually submitted.
     */
    public String run(ExpandedInput deliveredInput, SubmittedInput submittedUserInput) {
        return run(deliveredInput, submittedUserInput, RunScope.DEFAULT);
    }

    /** 带工具范围的运行入口；plan 模式用它把规划阶段收窄成只读，见 {@link RunScope}。 */
    public String run(ExpandedInput deliveredInput, SubmittedInput submittedUserInput, RunScope scope) {
        long generation = beginRun();
        runGeneration.set(generation);
        try {
            return runTurn(deliveredInput, submittedUserInput, scope == null ? RunScope.DEFAULT : scope);
        } finally {
            runGeneration.remove();
            endRun(generation);
        }
    }

    private String runTurn(ExpandedInput deliveredInput, SubmittedInput submittedUserInput, RunScope scope) {
        String userInput = deliveredInput.text();
        log.info("ReAct 开始运行: inputLength={}, scope={}", userInput.length(), scope);
        lastFinalContent = null;
        HookRunner hooks = toolRegistry.hooks();
        // SessionStart 在 UserPromptSubmit 之前：和 Claude Code 一样，会话开始的 hook 先于第一条输入
        runSessionStartHookIfPending(hooks);
        String promptHookContext = "";
        if (scope.userPromptHooks()) {
            HookResult promptHook = hooks.userPromptSubmit(submittedUserInput.text());
            if (promptHook.blocked()) {
                // 在任何状态变化之前返回：被拦的输入不进历史、不进 submittedInputs，也不触发浏览器记忆规则。
                // lastFinalContent 保持 null，plan 模式据此当成失败，不进审阅。
                log.info("UserPromptSubmit hook 拦下了这条输入: {}", promptHook.reason());
                conversationLedger.appendEvent("hook_block", "react", "agent", "user_prompt_submit",
                        Map.of("reason", promptHook.reason()));
                return "🪝 这条输入被 UserPromptSubmit hook 拦下：" + promptHook.reason();
            }
            promptHookContext = promptHook.context();
        }
        TurnToolPolicy turnToolPolicy = TurnToolPolicy.fromUserInput(submittedUserInput);
        pruneHistoricalImagePayloads();
        storeExplicitBrowserMemoryHint(submittedUserInput.text());
        submittedInputs.add(submittedUserInput.text());

        // 长期记忆索引一段对话只生成一次：system prompt 跟着记忆变的话，后面整段历史的提示词缓存都要作废。
        // 对话开始后新增、改过的条目写成一条通知，追加在这一轮的用户输入前面，见 MemoryIndexSnapshot
        MemoryIndexSnapshot.Refresh memory = memoryManager.refreshMemoryIndex(
                memoryManager.getContextProfile().memoryContextTokens());
        updateSystemPromptWithMemory(memory.index());
        if (memory.hasNotice()) {
            appendConversationMessage(LlmClient.Message.user(memory.notice()),
                    ConversationReplay.MEMORY_UPDATE_SOURCE);
        }
        // UserPromptSubmit hook 补充的上下文单独一条，放在用户输入前面：和记忆通知一样，
        // 模型要分得清哪些是用户说的、哪些是程序附上的
        if (!promptHookContext.isEmpty()) {
            appendConversationMessage(LlmClient.Message.user(HookPrompts.promptContext(promptHookContext)),
                    "hook_context");
        }

        // 添加用户输入到历史（如有 skill body 注入，前置到原文之前）
        String userMessageContent = SkillContextBuffer.prependTo(
                skillContextBuffer, userInput, "用户输入：");
        appendConversationMessage(ImageReferenceParser.userMessage(
                userMessageContent,
                Path.of(toolRegistry.getProjectPath())), "user_input");
        // 用来存储思考过程
        StringBuilder reasoningTranscript = new StringBuilder();
        StreamRenderer streamRenderer = new StreamRenderer(renderer());

        long startNanos = System.nanoTime();
        // 退出循环保险：停滞检查，token预算，轮数上线
        AgentBudget budget = AgentBudget.fromLlmClient(llmClient);
        // 收尾闸门：模型不再调工具时先过一道客观检查再放行。每次 run 一个实例，规则各自只触发一次。
        // 只读范围（plan 的规划阶段）调不了写入和执行工具，「声称改了」那条规则没有意义，和子 Agent 用同一个只读闸门。
        CompletionGate completionGate = scope.restrictsTools()
                ? CompletionGate.readOnlyFromSystemProperties()
                : CompletionGate.fromSystemProperties();
        StopHookGate stopHookGate = new StopHookGate(hooks, false);
        pushStatus(budget, startNanos, "running");

        // 主退出条件 = LLM 自己决定（不再调用工具就返回）；
        // budget 仅在显式 token / 硬轮数预算命中或检测到死循环时兜底；默认不限制轮数。
        while (true) {
            if (CancellationContext.isCancelled()) {
                log.info("ReAct 已取消（发起本轮调用前）");
                sealInterruptedTurn();
                pushStatus(budget, startNanos, "idle");
                return "⏹️ 已取消当前任务。";
            }
            // 调 LLM 前评估 conversationHistory 是否接近 window 上限；超阈值就把早期消息压缩成摘要。
            // 这是唯一的一道压缩，压的就是真正决定下一轮 input token 的那份消息列表。
            injectPendingLspDiagnostics();
            injectLoadedSkills();
            maybeCompactHistory();
            AgentBudget.ExitReason exitReason = budget.check();
            if (exitReason == AgentBudget.ExitReason.STAGNATION_DETECTED
                    && budget.consumeStagnationNudge()) {
                // 先提醒一次而不是直接收尾：模型打转多半是没意识到自己在重复，一句提醒常能跳出来。
                // 提醒每次 run 只发一次，之后再次攒满循环节才真正收尾。
                log.info("ReAct 循环检测到停滞，先提醒模型一次，再次停滞才收尾");
                appendConversationMessage(
                        LlmClient.Message.user(
                                budget.stagnationNudgeInstruction(budget.stagnationWindow())),
                        "stagnation_nudge");
                exitReason = budget.check();
            }
            if (exitReason != AgentBudget.ExitReason.WITHIN_BUDGET) {
                return finalizePartialResult(
                        exitReason, budget, startNanos, reasoningTranscript, streamRenderer);
            }

            int iteration = budget.beginIteration();

            try {
                // 工具定义每轮照发全量，范围只在调用时收：换工具列表会让提示词缓存从开头整段失效，见 RunScope
                List<LlmClient.Tool> toolDefinitions = llmClient.supportsTools()
                        ? toolRegistry.getToolDefinitions()
                        : null;
                TurnToolPolicy.ToolExposure toolExposure = turnToolPolicy.expose(toolDefinitions);
                if (scope.restrictsTools()) {
                    toolExposure = toolExposure.restrictCallsTo(scope.toolAllowlist(), scope.outOfScopeReason());
                }
                logRequestContext("ReaAct iteration=" + iteration, toolExposure.definitions());
                streamRenderer.beginThinking();
                // 调用 LLM
                LlmClient.ChatResponse response = llmClient.chat(
                        conversationHistory,
                        toolExposure.definitions(),
                        streamRenderer
                );
                LlmTraceLogger.logReasoning(log, "ReAct iteration=" + iteration, llmClient, response.reasoningContent());
                if (CancellationContext.isCancelled()) {
                    // 这次回复是在用户叫停之后才收完的，不进历史；用中断标记告诉模型上一轮没有完成。
                    log.info("ReAct 已取消（收到模型回复后）");
                    sealInterruptedTurn();
                    streamRenderer.finish();
                    pushStatus(budget, startNanos, "idle");
                    return "⏹️ 已取消当前任务。";
                }

                budget.recordTokens(response.inputTokens(), response.outputTokens(), response.cachedInputTokens());

                // 如果有工具调用
                if (response.hasToolCalls()) {
                    appendReasoning(reasoningTranscript, response.reasoningContent());
                    log.info("模型请求了 {} 个工具调用（第 {} 轮）", response.toolCalls().size(), iteration);
                    budget.recordToolCalls(response.toolCalls());
                    // 添加助手消息（包含工具调用）
                    appendConversationMessage(LlmClient.Message.assistant(
                            response.reasoningContent(),
                            response.content(),
                            response.toolCalls()
                    ), "llm_response");

                    // 在工具执行前就 flush 本轮流式渲染器，避免 TerminalMarkdownRenderer
                    // 内部 pending 缓冲区（仅按换行 flush）里的文本被 HITL 提示"跨过"
                    // 造成标题和内容错位。重置后下一轮迭代的 reasoning/content 会重新打印标题。
                    streamRenderer.resetBetweenIterations();
                    renderer().collapseIntermediateOutput();
                    renderer().appendToolCalls(
                            turnToolPolicy.visibleToolCalls(response.toolCalls(), toolExposure));

                    List<ToolExecutionResult> toolResults = executeToolCalls(
                            response.toolCalls(), iteration, turnToolPolicy, toolExposure);
                    for (ToolExecutionResult toolResult : toolResults) {
                        // 外部内容包进 untrusted 标签，PreToolUse / PostToolUse hook 的补充拼在标签外面
                        appendConversationMessage(
                                LlmClient.Message.tool(toolResult.id(), toolResult.historyContent()),
                                "tool_execution");
                    }
                    appendImageToolMessages(toolResults);
                    pushStatus(budget, startNanos, "running");

                    // 继续循环，让 LLM 根据工具结果继续思考
                    continue;
                }

                // 没有工具调用，直接返回结果
                appendReasoning(reasoningTranscript, response.reasoningContent());
                // Keep the delivery view compatible with providers that do not require
                // final-turn reasoning replay, while the raw ledger preserves the complete response.
                appendDeliveryAndLedger(
                        LlmClient.Message.assistant(response.content()),
                        LlmClient.Message.assistant(
                                response.reasoningContent(),
                                response.content()),
                        "llm_response");

                // 「不再调用工具」同时承载了两个语义：模型认为自己不需要工具了，和任务确实完成了。
                // 两者只在模型既诚实又有能力时重合，所以放行之前先过一道只看既成事实的客观检查。
                CompletionGate.Decision gateDecision = completionGate.evaluate(
                        CompletionGate.Facts.of(
                                response.content(),
                                budget.invokedToolNames(),
                                // 用全量注册表而不是本轮曝光：plan 规划阶段只曝光只读白名单，
                                // 模型把白名单外的工具调用写成正文时同样该拦。
                                toolRegistry.getToolDefinitions()));
                if (!gateDecision.accepted()) {
                    log.info("收尾闸门拦下第 {} 轮的结束: rule={}, interventions={}/{}",
                            iteration, gateDecision.rule(),
                            completionGate.totalInterventions(), completionGate.maxInterventions());
                    // 必须记哨兵：这一轮没有工具调用但循环还要继续，不记的话签名窗口会停在
                    // 闸门介入之前的状态，「我完成了」↔「还没」这种纯文本对打永远攒不满周期。
                    budget.recordToolCalls(null);
                    appendConversationMessage(
                            LlmClient.Message.user(gateDecision.instruction()),
                            gateDecision.actorTag());
                    streamRenderer.resetBetweenIterations();
                    renderer().stream().println(AnsiStyle.section(
                            "⚠️ 收尾检查未通过（" + gateDecision.rule() + "），已要求补完后重新作答"));
                    pushStatus(budget, startNanos, "running");
                    continue;
                }

                // 闸门放行之后再问用户配置的 Stop hook：闸门只看既成事实，hook 管的是用户自己的规矩
                StopHookGate.Decision stopDecision = stopHookGate.evaluate(response.content());
                if (stopDecision.continueRun()) {
                    log.info("Stop hook 要求继续（第 {} 次）: {}", stopDecision.continuations(), stopDecision.reason());
                    // 记哨兵，理由同收尾闸门：无工具轮也继续循环时不记，纯文本对打永远攒不满周期
                    budget.recordToolCalls(null);
                    appendConversationMessage(LlmClient.Message.user(stopDecision.instruction()), "stop_hook");
                    streamRenderer.resetBetweenIterations();
                    renderer().stream().println(AnsiStyle.section(
                            "🪝 Stop hook 要求继续：" + stopDecision.reasonFirstLine()));
                    pushStatus(budget, startNanos, "running");
                    continue;
                }
                if (stopDecision.limitReached()) {
                    log.info("Stop hook 仍要求继续，但本次 run 已继续 {} 次，按上限结束", stopDecision.continuations());
                    renderer().stream().println(AnsiStyle.section("🪝 Stop hook 仍要求继续，但这次已经继续了 "
                            + stopDecision.continuations() + " 次（上限），直接结束"));
                }

                // 记录 token 使用
                memoryManager.recordTokenUsage(budget.totalInputTokens(), budget.totalOutputTokens(), budget.totalCachedInputTokens());
                pushStatus(budget, startNanos, "idle");
                // iterations 是定预算阈值的唯一数据来源：光有 token 数看不出任务是"一轮读了个大文件"
                // 还是"转了二十轮小操作"，而这两者该配的安全阀完全不同。
                log.info("ReAct 运行结束（run finished）: iterations={}, inputTokens={}, outputTokens={}, cachedInputTokens={}, reasoningChars={}, answerChars={}",
                        budget.iteration(),
                        budget.totalInputTokens(),
                        budget.totalOutputTokens(),
                        budget.totalCachedInputTokens(),
                        response.reasoningContent() == null ? 0 : response.reasoningContent().length(),
                        response.content() == null ? 0 : response.content().length());
                if (log.isDebugEnabled()) {
                    log.debug("模型回答预览: {}", preview(response.content(), 500));
                }
                lastFinalContent = response.content() == null ? "" : response.content().trim();

                if (streamRenderer.hasStreamedOutput()) {
                    streamRenderer.finish();
                    return returnFinalResponseWhenStreamed ? lastFinalContent : "";
                }
                streamRenderer.clearThinkingPanel();
                return formatUserFacingResponse(reasoningTranscript.toString(), response.content());

            } catch (IOException e) {
                if (CancellationContext.isCancelled()) {
                    // 取消会中断工作线程，正在读的流抛 InterruptedIOException 走到这里——这是取消，不是调用失败。
                    log.info("ReAct 已取消（调用模型期间）");
                    sealInterruptedTurn();
                    streamRenderer.finish();
                    pushStatus(budget, startNanos, "idle");
                    return "⏹️ 已取消当前任务。";
                }
                log.error("ReAct 循环中调用模型失败", e);
                streamRenderer.finish();
                return "❌ 调用 LLM 失败: " + e.getMessage();
            }
        }
    }

    /**
     * 预算安全阀命中后只允许一次无工具模型调用，把已完成工作整理成可交付的部分结果。
     * 这次调用不重新进入 ReAct 循环，也不暴露任何工具。
     */
    private String finalizePartialResult(
            AgentBudget.ExitReason exitReason,
            AgentBudget budget,
            long startNanos,
            StringBuilder reasoningTranscript,
            StreamRenderer streamRenderer) {
        String description = budget.describeExit(exitReason);
        log.warn("ReAct 触发安全阀，转入收尾: reason={}, iteration={}, tokens={}/{}",
                exitReason, budget.iteration(),
                budget.totalInputTokens() + budget.totalOutputTokens(), budget.tokenBudget());

        appendConversationMessage(
                LlmClient.Message.user(budget.finalizationInstruction(exitReason)),
                "budget_finalization");
        renderer().stream().println(AnsiStyle.section("⚠️ 执行预算已触发，正在整理部分结果"));

        try {
            streamRenderer.beginThinking();
            LlmClient.ChatResponse response = llmClient.chat(
                    conversationHistory,
                    List.of(),
                    streamRenderer);
            budget.recordTokens(response.inputTokens(), response.outputTokens(), response.cachedInputTokens());
            appendReasoning(reasoningTranscript, response.reasoningContent());

            String responseContent = response.content() == null ? "" : response.content().trim();
            String partialResult = formatPartialResult(description, responseContent);
            lastFinalContent = partialResult;
            appendDeliveryAndLedger(
                    LlmClient.Message.assistant(partialResult),
                    LlmClient.Message.assistant(response.reasoningContent(), partialResult),
                    "budget_finalization_response");
            memoryManager.recordTokenUsage(
                    budget.totalInputTokens(),
                    budget.totalOutputTokens(),
                    budget.totalCachedInputTokens());
            pushStatus(budget, startNanos, "idle");

            if (streamRenderer.hasStreamedOutput()) {
                streamRenderer.finish();
                return returnFinalResponseWhenStreamed ? partialResult : "";
            }
            streamRenderer.clearThinkingPanel();
            return formatUserFacingResponse(reasoningTranscript.toString(), partialResult);
        } catch (IOException e) {
            if (CancellationContext.isCancelled()) {
                log.info("ReAct 安全阀收尾时被取消");
                sealInterruptedTurn();
                streamRenderer.finish();
                pushStatus(budget, startNanos, "idle");
                return "⏹️ 已取消当前任务。";
            }
            log.error("ReAct 安全阀收尾时调用模型失败", e);
            streamRenderer.finish();
            pushStatus(budget, startNanos, "idle");
            return formatPartialResult(description, "收尾调用失败：" + e.getMessage());
        }
    }

    private String formatPartialResult(String description, String content) {
        String heading = "⚠️ 部分完成（" + description + "）";
        return content == null || content.isBlank() ? heading : heading + "\n\n" + content;
    }

    /**
     * 清空对话历史并重建基础系统提示，不影响长期记忆条目
     */
    public void clearHistory() {
        // 新的一段对话：SessionStart 在下一条输入时以 clear 为来源重跑，先把旧的上下文从 system prompt 里拿掉
        sessionHookContext = "";
        pendingSessionStartSource = "clear";
        LlmClient.Message systemMessage = LlmClient.Message.system(buildSystemPrompt(""));
        synchronized (historyLock) {
            // 取消后还没退出的旧线程醒来时，不能把结果写进清空后的历史。
            invalidateInFlightRunLocked();
            conversationLedger.appendEvent(
                    "history_clear",
                    "react",
                    "agent",
                    "slash_clear",
                    Map.of("discardedViewMessages", conversationHistory.size()));
            conversationHistory.clear();
            appendConversationMessage(systemMessage, "history_reset");
            toolRegistry.onConversationCleared();
            submittedInputs.clear();
            memoryManager.resetMemoryIndex();
        }

        if (skillContextBuffer != null) {
            skillContextBuffer.clear();
        }
    }

    /**
     * 手动压缩当前 ReAct 对话历史，不等待上下文窗口阈值触发。
     */
    public CompactionResult compactHistoryNow() {
        // /compact 只在两轮之间触发，此时还挂着的那一轮必然是取消后没退出的旧线程：先收拾干净再压，
        // 否则它的调用可能被压进摘要，醒来补的结果就成了没有对应调用的孤立结果。
        abandonInterruptedRun();
        long beforeTokens = estimateCurrentContextTokens();
        int beforeMessages = conversationHistory.size();
        try {
            List<LlmClient.Message> working = new ArrayList<>(conversationHistory);
            boolean compacted = historyCompactor.compactNow(working) && replaceHistoryIfCurrent(working);
            if (compacted) {
                recordCompaction("manual", beforeMessages, beforeTokens);
                refreshMemoryIndexAfterCompaction();
            }
            return new CompactionResult(compacted, beforeTokens, estimateCurrentContextTokens(), null);
        } catch (Exception e) {
            log.warn("手动压缩对话历史失败", e);
            return new CompactionResult(false, beforeTokens, estimateCurrentContextTokens(), e.getMessage());
        }
    }

    public record CompactionResult(boolean compacted, long beforeTokens, long afterTokens, String error) {
    }

    public record RestoreResult(int restoredMessages, long afterTokens) {
    }

    /**
     * 用一份回放出来的历史替换当前 conversationHistory。
     *
     * <p><b>system prompt 用当前会话的，不用回放出来的那条。</b>ledger 里那条 system 嵌着当时的
     * 长期记忆索引、MCP resource 索引和 skill 索引，全都过期了；而且它反映的是旧会话的配置，
     * 不是现在这个进程的。恢复对话内容是目的，恢复一份陈旧的指令不是。</p>
     *
     * <p>替换本身和 {@code ConversationHistoryCompactor.replaceInPlace} 同样处理：
     * 先备份再换，失败原样回滚。理由一样——conversationHistory 是长生命周期字段，
     * 中途抛异常留在空列表上，下一轮 run 就从零开始了。</p>
     */
    public RestoreResult restoreConversationHistory(List<LlmClient.Message> restored) {
        List<LlmClient.Message> rebuilt = new ArrayList<>();
        rebuilt.add(conversationHistory.isEmpty() || !"system".equals(conversationHistory.get(0).role())
                ? LlmClient.Message.system(buildSystemPrompt(""))
                : conversationHistory.get(0));
        if (restored != null) {
            for (LlmClient.Message message : restored) {
                if (message == null || "system".equals(message.role())) {
                    continue;
                }
                rebuilt.add(message);
            }
        }

        synchronized (historyLock) {
            invalidateInFlightRunLocked();
            List<LlmClient.Message> previous = new ArrayList<>(conversationHistory);
            try {
                conversationHistory.clear();
                conversationHistory.addAll(rebuilt);
            } catch (Throwable failure) {
                try {
                    conversationHistory.clear();
                    conversationHistory.addAll(previous);
                } catch (Throwable rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
            // 换成了另一段对话：模型知道哪些记忆、用户亲手提交过哪些原文，都要从这段对话重新算
            submittedInputs.clear();
            memoryManager.resetMemoryIndex();
            // SessionStart 在下一条输入时以 resume 为来源重跑；system prompt 那时按新结果重建
            sessionHookContext = "";
            pendingSessionStartSource = "resume";
        }

        conversationLedger.appendEvent(
                "history_restore",
                "react",
                "agent",
                "slash_resume",
                Map.of(
                        "restoredMessages", rebuilt.size() - 1,
                        "afterTokens", estimateCurrentContextTokens()));
        log.info("已从会话记录恢复对话历史: messages={}, tokens={}",
                rebuilt.size() - 1, estimateCurrentContextTokens());
        return new RestoreResult(rebuilt.size() - 1, estimateCurrentContextTokens());
    }

    /** 当前状态栏快照：ctx 表示下一轮请求仍会携带的上下文估算，不含累计 in/out 用量。 */
    public StatusInfo currentStatus(String phase) {
        String normalizedPhase = phase == null || phase.isBlank() ? "idle" : phase;
        String model = llmClient == null ? "—" : llmClient.getModelName();
        long contextWindow = llmClient == null ? 0L : llmClient.maxContextWindow();
        boolean hitl = Boolean.TRUE.equals(hitlEnabledSupplier.get());
        long contextTokens = estimateCurrentContextTokens();
        if ("idle".equals(normalizedPhase)) {
            return StatusInfo.idle(model, contextWindow, contextTokens, hitl);
        }
        return StatusInfo.active(model, contextWindow, contextTokens, hitl, normalizedPhase);
    }

    /**
     * 将记忆上下文注入到 system prompt 中（替换 conversationHistory[0]）
     */
    private void updateSystemPromptWithMemory(String memoryContext) {
        LlmClient.Message systemMessage = LlmClient.Message.system(buildSystemPrompt(memoryContext));
        installSystemPrompt(systemMessage);
        conversationLedger.appendMessage(
                "react", "agent", "memory_context_refresh", systemMessage);
    }

    /**
     * 把 system prompt 装回 index 0。
     *
     * 不直接 {@code set(0, …)}：那等于断言「index 0 一定是 system」，而这条不变量没有任何地方强制。
     * 真被破坏时 set 会把别人的消息静默覆盖掉——最坏情况是刚压缩出来的那条摘要，
     * 表面上 system prompt「自己恢复了」，实际赔进去一整段上下文，
     * 事后只看得到「上下文莫名少了一块」，根本追不到这一行。
     * 所以改成：位置对就替换，不对就插入，另外留一条 warn 指向真正该修的写入方。
     */
    private void installSystemPrompt(LlmClient.Message systemMessage) {
        if (conversationHistory.isEmpty()) {
            conversationHistory.add(systemMessage);
            return;
        }
        String head = conversationHistory.get(0).role();
        if ("system".equals(head)) {
            conversationHistory.set(0, systemMessage);
            return;
        }
        log.warn("conversationHistory[0] 的角色是 '{}' 而不是 'system'，改为插入 system prompt、不覆盖原消息。"
                + "「system 固定在 index 0」这条不变量已被破坏，应当修正写入方。", head);
        conversationHistory.add(0, systemMessage);
    }

    private String buildSystemPrompt(String memoryContext) {
        return promptAssembler.assemble(PromptMode.AGENT, PromptContext.builder()
                .projectMemoryContext(buildProjectMemoryContext())
                .memoryContext(memoryContext)
                .externalContext(buildExternalContext())
                .skillIndex(buildSkillIndex())
                .hookContext(sessionHookContext)
                .environmentContext(EnvironmentInfo.describe(
                        Path.of(toolRegistry.getProjectPath()),
                        llmClient == null ? null : llmClient.getProviderName() + " / " + llmClient.getModelName()))
                .toolsEnabled(llmClient == null || llmClient.supportsTools())
                .build());
    }

    private void maybeCompactHistory() {
        if (historyCompactor == null) return;
        int trigger = memoryManager.getContextProfile().compressionTriggerTokens();
        int beforeMessages = conversationHistory.size();
        long beforeTokens = estimateCurrentContextTokens();
        // 和压缩器自己的判断用同一个估算：没超阈值时它什么都不做，这里也就不闪一下转圈
        boolean overTrigger = com.paicli.memory.TokenBudget.estimateMessagesTokens(conversationHistory) >= trigger;
        try {
            if (overTrigger) {
                // 生成摘要要调一次模型，可能要等几十秒；以前这段时间屏幕上没有任何动静
                renderer().beginThinking("Compacting context");
            }
            // 在副本上压：生成摘要要调一次模型，取消后线程可能卡在这次调用里，
            // 醒来再整份写回就会覆盖掉下一轮的历史。写回前按编号核对，这一轮已作废就丢弃。
            List<LlmClient.Message> working = new ArrayList<>(conversationHistory);
            ConversationHistoryCompactor.Outcome outcome;
            try {
                outcome = historyCompactor.compactWhenNeeded(working, trigger);
            } finally {
                if (overTrigger) {
                    renderer().endThinking();
                }
            }
            if (outcome.changed() && replaceHistoryIfCurrent(working)) {
                recordCompaction("automatic", beforeMessages, beforeTokens);
                refreshMemoryIndexAfterCompaction();
                renderer().stream().println("📦 上下文接近窗口上限，" + outcome.describe() + "。");
            }
        } catch (Exception e) {
            log.warn("自动压缩对话历史失败", e);
        }
    }

    /**
     * 压缩之后提示词缓存本来就作废了，顺带按当前记忆重新生成索引：之前追加的变化通知可能已经被压进摘要，
     * 新索引把它们都包含进来。只能放在压缩之后——full 模式的摘要请求要复用压缩前的前缀才命中缓存。
     */
    private void refreshMemoryIndexAfterCompaction() {
        memoryManager.resetMemoryIndex();
        updateSystemPromptWithMemory(memoryManager.refreshMemoryIndex(
                memoryManager.getContextProfile().memoryContextTokens()).index());
    }

    private void pruneHistoricalImagePayloads() {
        int messageCount = 0;
        int imageCount = 0;
        for (int i = 0; i < conversationHistory.size(); i++) {
            LlmClient.Message message = conversationHistory.get(i);
            int images = message.imagePartCount();
            if (images <= 0) {
                continue;
            }
            conversationHistory.set(i, message.withoutImageContent());
            messageCount++;
            imageCount += images;
        }
        if (imageCount > 0) {
            log.info("新一轮开始前已剥离历史图片: messages={}, images={}",
                    messageCount, imageCount);
        }
    }

    private void injectPendingLspDiagnostics() {
        LspDiagnosticReport report = toolRegistry.flushPendingLspDiagnostics();
        if (report == null || report.isEmpty()) {
            return;
        }
        appendConversationMessage(
                LlmClient.Message.user(report.promptText()),
                "lsp_diagnostics");
        renderer().stream().println(report.displayText());
        log.info("已把 LSP 诊断注入 ReAct 对话");
    }

    /** 上一轮调过 load_skill 的话，正文在这次调模型之前进对话，而不是等到用户下一条输入。 */
    private void injectLoadedSkills() {
        String loadedSkills = SkillContextBuffer.drainForInjection(skillContextBuffer);
        if (loadedSkills.isEmpty()) {
            return;
        }
        appendConversationMessage(LlmClient.Message.user(loadedSkills), "skill_injection");
        log.info("已把 load_skill 读到的 skill 说明注入 ReAct 对话");
    }

    /**
     * 一段对话的第一条输入之前跑一次 SessionStart hook，结果存进 {@link #sessionHookContext}，
     * 随后 {@link #updateSystemPromptWithMemory} 重建 system prompt 时带上。
     */
    private void runSessionStartHookIfPending(HookRunner hooks) {
        String source = pendingSessionStartSource;
        if (source == null) {
            return;
        }
        pendingSessionStartSource = null;
        hooks.bindSession(conversationLedger.sessionId(), conversationLedger.file());
        HookResult result = hooks.sessionStart(source);
        sessionHookContext = HookPrompts.sessionContext(result.context());
        if (result.hasContext()) {
            log.info("SessionStart hook 注入了上下文: source={}, chars={}", source, result.context().length());
            renderer().stream().println(AnsiStyle.subtle(
                    "🪝 SessionStart hook 注入了 " + result.context().length() + " 字上下文"));
        }
    }

    private String buildSkillIndex() {
        if (skillRegistry == null) return "";
        try {
            return SkillIndexFormatter.format(skillRegistry.enabledSkills());
        } catch (Exception e) {
            log.warn("生成 skill 索引失败", e);
            return "";
        }
    }

    private String buildExternalContext() {
        if (!memoryManager.getContextProfile().mcpResourceIndexEnabled()) {
            return "";
        }
        try {
            String context = externalContextSupplier.get();
            return context == null ? "" : context.trim();
        } catch (Exception e) {
            log.warn("生成外部上下文失败", e);
            return "";
        }
    }

    private String buildProjectMemoryContext() {
        try {
            return ProjectMemoryLoader.createDefault(Path.of(toolRegistry.getProjectPath())).loadForPrompt();
        } catch (Exception e) {
            log.warn("加载 PAI.md 项目记忆失败", e);
            return "";
        }
    }

    /**
     * 获取对话历史（用于调试）
     */
    public List<LlmClient.Message> getConversationHistory() {
        return new ArrayList<>(conversationHistory);
    }

    public ConversationLedger getConversationLedger() {
        return conversationLedger;
    }

    /**
     * 获取记忆管理器
     */
    public MemoryManager getMemoryManager() {
        return memoryManager;
    }

    private void storeExplicitBrowserMemoryHint(String userInput) {
        // 只看用户亲手提交的原文，不看历史里的消息：tool 结果（web_fetch 页面正文、search 摘要等）、
        // @ 展开进 user 消息的文件正文、长期记忆的变化通知里的 URL，都不能被当成用户授权的域名，
        // 否则 lastUrlHost 会把登录态复用绑到用户从没提过的站点上。
        String fact = ExplicitMemoryHints.browserLoginFact(userInput, List.copyOf(submittedInputs));
        if (fact != null && !fact.isBlank()) {
            memoryManager.storeFact(fact, "global");
        }
    }

    public String getContextStatus() {
        com.paicli.context.ContextProfile profile = memoryManager.getContextProfile();
        int window = profile.maxContextWindow();
        int triggerTokens = profile.compressionTriggerTokens();

        // 分类估算 token 占用
        int systemTokens = 0, userTokens = 0, assistantTokens = 0, toolTokens = 0;
        int systemCount = 0, userCount = 0, assistantCount = 0, toolCount = 0;
        for (LlmClient.Message msg : conversationHistory) {
            int t = com.paicli.memory.TokenBudget.estimateMessagesTokens(java.util.List.of(msg));
            switch (msg.role()) {
                case "system" -> { systemTokens += t; systemCount++; }
                case "user" -> { userTokens += t; userCount++; }
                case "assistant" -> { assistantTokens += t; assistantCount++; }
                case "tool" -> { toolTokens += t; toolCount++; }
            }
        }
        int messagesTokens = userTokens + assistantTokens + toolTokens;
        int toolsSchemaTokens = estimateToolsSchemaTokens();
        int total = systemTokens + messagesTokens + toolsSchemaTokens;
        double ratio = window > 0 ? (double) total / window : 0;
        int triggerRemaining = Math.max(0, triggerTokens - total);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("📊 Context Usage   %s   window: %s%n",
                modelLabel(), formatTokens(window)));
        sb.append("\n  ").append(progressBar(ratio, 30))
                .append(String.format("  %d%%  (%s / %s)%n",
                        (int) Math.round(ratio * 100), formatTokens(total), formatTokens(window)));
        sb.append("\n  当前占用细分:\n");
        sb.append(formatLine("System prompt",      systemTokens,    window, systemCount));
        sb.append(formatLine("Tools schema",       toolsSchemaTokens, window, -1));
        sb.append(formatLine("Conversation",       messagesTokens, window,
                userCount + assistantCount + toolCount));
        sb.append("    ─────────────────────────────────\n");
        sb.append(String.format("    合计:              %8s  (%4.1f%%)%n",
                formatTokens(total), ratio * 100));
        sb.append(String.format("%n  压缩阈值: %s (%d%%)   距压缩还有: %s%n",
                formatTokens(triggerTokens),
                (int) (profile.compressionTriggerRatio() * 100),
                formatTokens(triggerRemaining)));
        sb.append("  MCP resources 自动索引: ")
                .append(profile.mcpResourceIndexEnabled() ? "开启" : "关闭（window 不足 32k）")
                .append("\n");
        sb.append("  prompt cache: ").append(profile.promptCacheMode()).append("\n");
        sb.append("\n");
        sb.append(memoryManager.getSystemStatus());
        return sb.toString();
    }

    private String modelLabel() {
        if (llmClient == null) return "(no model)";
        return llmClient.getModelName() + " (" + llmClient.getProviderName() + ")";
    }

    private int estimateToolsSchemaTokens() {
        try {
            return com.paicli.memory.MemoryEntry.estimateTokens(
                    new ObjectMapper().writeValueAsString(toolRegistry.getToolDefinitions()));
        } catch (Exception e) {
            return 0;
        }
    }

    private long estimateCurrentContextTokens() {
        long messageTokens = com.paicli.memory.TokenBudget.estimateMessagesTokens(conversationHistory);
        return Math.max(0L, messageTokens + estimateToolsSchemaTokens());
    }

    private void logRequestContext(String scope, List<LlmClient.Tool> tools) {
        if (!log.isInfoEnabled()) {
            return;
        }
        int systemTokens = 0;
        int userTokens = 0;
        int assistantTokens = 0;
        int toolMessageTokens = 0;
        int imageParts = 0;
        int messages = 0;
        StringBuilder imageDetails = new StringBuilder();
        for (int messageIndex = 0; messageIndex < conversationHistory.size(); messageIndex++) {
            LlmClient.Message msg = conversationHistory.get(messageIndex);
            messages++;
            int tokens = com.paicli.memory.TokenBudget.estimateMessagesTokens(List.of(msg));
            imageParts += msg.imagePartCount();
            appendImageDetails(imageDetails, msg, messageIndex);
            switch (msg.role()) {
                case "system" -> systemTokens += tokens;
                case "user" -> userTokens += tokens;
                case "assistant" -> assistantTokens += tokens;
                case "tool" -> toolMessageTokens += tokens;
                default -> {
                }
            }
        }
        int toolsSchemaTokens = 0;
        int toolCount = tools == null ? 0 : tools.size();
        if (tools != null && !tools.isEmpty()) {
            try {
                toolsSchemaTokens = com.paicli.memory.MemoryEntry.estimateTokens(
                        new ObjectMapper().writeValueAsString(tools));
            } catch (Exception e) {
                log.debug("估算工具定义 token 数失败", e);
            }
        }
        int estimatedTotal = systemTokens + userTokens + assistantTokens + toolMessageTokens + toolsSchemaTokens;
        log.info("模型请求上下文 [{}]: messages={}, images={}, systemTokens={}, userTokens={}, assistantTokens={}, toolMessageTokens={}, tools={}, toolsSchemaTokens={}, estimatedTotal={}",
                scope, messages, imageParts, systemTokens, userTokens, assistantTokens, toolMessageTokens,
                toolCount, toolsSchemaTokens, estimatedTotal);
        if (!imageDetails.isEmpty()) {
            log.info("模型请求中的图片 [{}]: {}", scope, imageDetails);
        }
    }

    private void appendImageDetails(StringBuilder sb, LlmClient.Message msg, int messageIndex) {
        if (msg == null || !msg.hasContentParts()) {
            return;
        }
        for (int partIndex = 0; partIndex < msg.contentParts().size(); partIndex++) {
            LlmClient.ContentPart part = msg.contentParts().get(partIndex);
            if (part == null || !part.isImage()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append("; ");
            }
            String payload = "image_url".equals(part.type()) ? part.imageUrl() : part.imageBase64();
            sb.append("#").append(messageIndex)
                    .append(".").append(partIndex)
                    .append(" role=").append(msg.role())
                    .append(" type=").append(part.type())
                    .append(" mime=").append(part.mimeType() == null ? "-" : part.mimeType())
                    .append(" payloadChars=").append(payload == null ? 0 : payload.length())
                    .append(" sha256=").append(shortSha256(payload));
        }
    }

    private String shortSha256(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            return "unavailable";
        }
    }

    private static String formatLine(String label, int tokens, int window, int count) {
        double pct = window > 0 ? (double) tokens / window * 100 : 0;
        String countLabel = count >= 0 ? String.format("  [%d 条]", count) : "";
        return String.format("    %-18s %8s  (%4.1f%%)%s%n",
                label + ":", formatTokens(tokens), pct, countLabel);
    }

    private static String progressBar(double ratio, int width) {
        ratio = Math.max(0, Math.min(1, ratio));
        int filled = (int) Math.round(ratio * width);
        StringBuilder bar = new StringBuilder("[");
        for (int i = 0; i < width; i++) {
            bar.append(i < filled ? '█' : '░');
        }
        bar.append("]");
        return bar.toString();
    }

    private static String formatTokens(int tokens) {
        if (tokens >= 1_000_000) return String.format("%.1fM", tokens / 1_000_000.0);
        if (tokens >= 1_000)     return String.format("%.1fk", tokens / 1_000.0);
        return String.valueOf(tokens);
    }

    /**
     * 获取工具注册表（用于同步项目路径等配置）
     */
    public ToolRegistry getToolRegistry() {
        return toolRegistry;
    }

    /** 把当前预算/耗时/HITL 状态推送给 renderer 状态栏。 */
    private void pushStatus(AgentBudget budget, long startNanos, String phase) {
        try {
            String model = llmClient == null ? "—" : llmClient.getModelName();
            long totalTokens = budget == null ? 0L
                    : (long) (budget.totalInputTokens() + budget.totalOutputTokens());
            long contextWindow = llmClient == null ? 0L : llmClient.maxContextWindow();
            boolean hitl = Boolean.TRUE.equals(hitlEnabledSupplier.get());
            long elapsed = (System.nanoTime() - startNanos) / 1_000_000L;
            String cost = budget == null ? null : TokenUsageFormatter.estimatedCostCny(
                    llmClient,
                    budget.totalInputTokens(),
                    budget.totalOutputTokens(),
                    budget.totalCachedInputTokens());
            renderer().updateStatus(StatusInfo.tokens(
                    model,
                    contextWindow,
                    estimateCurrentContextTokens(),
                    budget == null ? 0L : budget.totalInputTokens(),
                    budget == null ? 0L : budget.totalOutputTokens(),
                    budget == null ? 0L : budget.totalCachedInputTokens(),
                    cost,
                    hitl,
                    elapsed,
                    phase == null || phase.isBlank()
                            ? (totalTokens > 0 || elapsed > 0 ? "running" : "idle")
                            : phase));
        } catch (Exception e) {
            log.debug("推送状态失败", e);
        }
    }

    private void appendReasoning(StringBuilder reasoningTranscript, String reasoningContent) {
        if (reasoningContent == null || reasoningContent.isBlank()) {
            return;
        }
        if (!reasoningTranscript.isEmpty()) {
            reasoningTranscript.append("\n\n");
        }
        reasoningTranscript.append(reasoningContent.trim());
    }

    private List<ToolExecutionResult> executeToolCalls(List<LlmClient.ToolCall> toolCalls,
                                                       int iteration,
                                                       TurnToolPolicy turnToolPolicy,
                                                       TurnToolPolicy.ToolExposure toolExposure) {
        List<ToolInvocation> invocations = new ArrayList<>();
        for (LlmClient.ToolCall toolCall : toolCalls) {
            String toolName = toolCall.name();
            String toolArgs = toolCall.arguments();
            log.info("调度工具: {} (iteration={})", toolName, iteration);
            log.debug("工具参数 [{}]: {}", toolName, toolArgs);
            invocations.add(new ToolInvocation(toolCall.id(), toolName, toolArgs));
        }

        if (invocations.size() > 1) {
            log.info("并行执行 {} 个工具调用 (iteration={})", invocations.size(), iteration);
        }
        // 实际就这一行执行
        List<ToolExecutionResult> results;
        try (ToolWaitIndicator waiting = ToolWaitIndicator.start(renderer(), invocations)) {
            results = turnToolPolicy.execute(toolRegistry, invocations, toolExposure, waiting::finished);
        }
        for (ToolExecutionResult result : results) {
            log.debug("工具结果预览 [{}]: {}", result.name(), preview(result.result(), 300));
            emitToolResultSummary(result);
        }
        return results;
    }

    private void emitToolResultSummary(ToolExecutionResult result) {
        if (result == null || result.name() == null) {
            return;
        }
        String resultText = result.result() == null ? "" : result.result();
        if (resultText.startsWith("🛡️ 工具调用已拒绝")) {
            renderer().stream().println(AnsiStyle.subtle("  → " + resultText));
            return;
        }
        String summary = switch (result.name()) {
            case "web_search" -> webSearchSummary(result);
            case "web_fetch" -> webFetchSummary(result);
            default -> "";
        };
        if (!summary.isBlank()) {
            renderer().stream().println(AnsiStyle.subtle("  → " + summary));
        }
    }

    private String webSearchSummary(ToolExecutionResult result) {
        String text = result.result() == null ? "" : result.result();
        boolean stepSearch = isStepSearchResult(text);
        if (text.startsWith("搜索失败") || text.startsWith("⚠️") || text.startsWith("🛡️")
                || text.contains("未找到相关结果")) {
            return compactOneLine(text, 120);
        }
        long count = text.lines().filter(line -> line.matches("^\\d+\\.\\s+.*")).count();
        String query = extractJsonArg(result.argumentsJson(), "query");
        String label = query.isBlank() ? "搜索结果" : "搜索 \"" + query + "\"";
        if (stepSearch) {
            label = "StepSearch · " + label;
        }
        return count > 0
                ? label + " 返回 " + count + " 条结果"
                : label + " 已返回结果";
    }

    private String webFetchSummary(ToolExecutionResult result) {
        String text = result.result() == null ? "" : result.result();
        boolean stepSearch = isStepSearchResult(text);
        String url = extractJsonArg(result.argumentsJson(), "url");
        String target = url.isBlank() ? "页面" : compactOneLine(url.replaceFirst("^https?://", ""), 80);
        String verb = stepSearch ? "StepSearch · 抓取 " : "抓取 ";
        if (text.startsWith("抓取失败") || text.startsWith("❌") || text.startsWith("🛡️")) {
            return verb + target + " 失败: " + compactOneLine(text, 100);
        }
        String title = text.lines()
                .filter(line -> line.startsWith("📄 标题:"))
                .map(line -> line.substring("📄 标题:".length()).trim())
                .findFirst()
                .orElse("");
        String length = text.lines()
                .filter(line -> line.startsWith("📏 正文"))
                .findFirst()
                .orElse("");
        if (!title.isBlank() && !length.isBlank()) {
            return verb + target + " 完成: " + title + " · " + length.replace("📏 ", "");
        }
        if (!title.isBlank()) {
            return verb + target + " 完成: " + title;
        }
        return verb + target + " 完成";
    }

    private boolean isStepSearchResult(String text) {
        return text != null && text.startsWith("🔍 [StepSearch]")
                || text != null && text.startsWith("🌐 [StepSearch]");
    }

    private String extractJsonArg(String json, String key) {
        if (json == null || json.isBlank() || key == null || key.isBlank()) {
            return "";
        }
        try {
            return new ObjectMapper().readTree(json).path(key).asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private String compactOneLine(String text, int maxLength) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String value = text.replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .findFirst()
                .orElse("")
                .replaceAll("\\s+", " ");
        return value.length() > maxLength ? value.substring(0, Math.max(0, maxLength - 3)) + "..." : value;
    }

    private void appendImageToolMessages(List<ToolExecutionResult> toolResults) {
        if (toolResults == null || toolResults.isEmpty()) {
            return;
        }
        for (ToolExecutionResult result : toolResults) {
            if (!result.hasImageParts()) {
                continue;
            }
            List<LlmClient.ContentPart> parts = new ArrayList<>();
            parts.add(LlmClient.ContentPart.text(PromptRepository.renderBuiltinRequired("injections/tool-image.md",
                    Map.of("tool", result.name()))));
            parts.addAll(result.imageParts());
            appendConversationMessage(
                    LlmClient.Message.user(parts),
                    "image_tool_result");
        }
    }

    private void appendConversationMessage(LlmClient.Message message, String source) {
        appendDeliveryAndLedger(message, message, source);
    }

    /**
     * 历史与账本的唯一写入口。delivery 进 conversationHistory（下一轮真正发给模型的），
     * ledger 进账本（可以比 delivery 多带 reasoning）。已作废那一轮的写入整条丢弃，两边都不落。
     */
    private void appendDeliveryAndLedger(LlmClient.Message delivery, LlmClient.Message ledger, String source) {
        synchronized (historyLock) {
            if (isStaleRunLocked()) {
                log.info("丢弃已作废 ReAct 轮次的历史写入: source={}", source);
                return;
            }
            conversationHistory.add(delivery);
            conversationLedger.appendMessage("react", "agent", source, ledger);
        }
    }

    /** 用压缩后的副本整份替换历史；这一轮已作废时什么都不做并返回 false。 */
    private boolean replaceHistoryIfCurrent(List<LlmClient.Message> replacement) {
        synchronized (historyLock) {
            if (isStaleRunLocked()) {
                log.info("丢弃已作废 ReAct 轮次的历史压缩结果");
                return false;
            }
            conversationHistory.clear();
            conversationHistory.addAll(replacement);
            return true;
        }
    }

    private boolean isStaleRunLocked() {
        Long generation = runGeneration.get();
        return generation != null && generation != historyGeneration;
    }

    private long beginRun() {
        synchronized (historyLock) {
            if (runInFlight) {
                // 上一轮取消后线程还没退出，调用方也没有作废它（TUI、微信取消时都不等）。
                // 在这里收拾：不然这一轮的请求带着「调用发出、结果没写」的半截历史，直接 400。
                log.warn("新一轮开始时上一轮 ReAct 仍未结束，按中断收尾");
                sealInterruptedTurnLocked();
            }
            runInFlight = true;
            return ++historyGeneration;
        }
    }

    private void endRun(long generation) {
        synchronized (historyLock) {
            if (historyGeneration == generation) {
                runInFlight = false;
            }
        }
    }

    private void invalidateInFlightRunLocked() {
        historyGeneration++;
        runInFlight = false;
    }

    /**
     * 取消后等不到工作线程退出时由调用方调用：作废这一轮，并把历史收拾成能继续用的样子。
     * 作废之后，旧线程醒来写的任何东西都会被丢弃；没有这一轮在跑时什么都不做。
     */
    public void abandonInterruptedRun() {
        synchronized (historyLock) {
            if (!runInFlight) {
                return;
            }
            log.info("作废被中断的 ReAct 轮次，其工作线程之后的写入都会丢弃");
            invalidateInFlightRunLocked();
            sealInterruptedTurnLocked();
        }
    }

    /** 工作线程自己在取消检查点收尾用；这一轮已被作废时，收尾已经由作废方做过了。 */
    private void sealInterruptedTurn() {
        synchronized (historyLock) {
            if (isStaleRunLocked()) {
                return;
            }
            sealInterruptedTurnLocked();
        }
    }

    /**
     * 把被中断的这一轮收成合法的历史。
     *
     * <p>先给没有结果的工具调用各补一条结果：接口要求每个调用后面紧跟它的结果，少一条，
     * 下一次请求在到达模型之前就被拒（400）。再追加一条中断标记，让模型知道上一轮是被用户叫停的，
     * 而不是没回答或已经做完。重复调用不会叠出第二条标记。</p>
     */
    private void sealInterruptedTurnLocked() {
        List<String> missing = toolCallIdsWithoutResults();
        for (String toolCallId : missing) {
            appendConversationMessage(LlmClient.Message.tool(toolCallId, ABANDONED_TOOL_RESULT), "interrupt_tool_result");
        }
        LlmClient.Message last = conversationHistory.isEmpty() ? null : conversationHistory.get(conversationHistory.size() - 1);
        if (last != null && "user".equals(last.role())
                && (INTERRUPT_MARKER.equals(last.content()) || INTERRUPT_MARKER_DURING_TOOLS.equals(last.content()))) {
            return;
        }
        boolean duringTools = !missing.isEmpty() || (last != null && "tool".equals(last.role()));
        appendConversationMessage(
                LlmClient.Message.user(duringTools ? INTERRUPT_MARKER_DURING_TOOLS : INTERRUPT_MARKER),
                "user_interrupt");
    }

    /** 最后一条带工具调用的 assistant 消息里，后面还没有对应结果的调用 id（保持原顺序）。 */
    private List<String> toolCallIdsWithoutResults() {
        for (int i = conversationHistory.size() - 1; i >= 0; i--) {
            LlmClient.Message message = conversationHistory.get(i);
            if (!"assistant".equals(message.role()) || message.toolCalls() == null || message.toolCalls().isEmpty()) {
                continue;
            }
            java.util.Set<String> answered = new java.util.HashSet<>();
            for (int j = i + 1; j < conversationHistory.size(); j++) {
                LlmClient.Message later = conversationHistory.get(j);
                if ("tool".equals(later.role()) && later.toolCallId() != null) {
                    answered.add(later.toolCallId());
                }
            }
            List<String> missing = new ArrayList<>();
            for (LlmClient.ToolCall call : message.toolCalls()) {
                if (call.id() != null && !answered.contains(call.id())) {
                    missing.add(call.id());
                }
            }
            return missing;
        }
        return List.of();
    }

    private void recordCompaction(String source, int beforeMessages, long beforeTokens) {
        conversationLedger.appendEvent(
                "compaction",
                "react",
                "agent",
                source,
                Map.of(
                        "beforeMessages", beforeMessages,
                        "afterMessages", conversationHistory.size(),
                        "beforeTokens", beforeTokens,
                        "afterTokens", estimateCurrentContextTokens()));
    }

    private String formatUserFacingResponse(String reasoningContent, String answer) {
        String normalizedReasoning = reasoningContent == null ? "" : reasoningContent.trim();
        String normalizedAnswer = answer == null ? "" : answer.trim();

        if (!renderer().rendersReasoning() || normalizedReasoning.isEmpty()) {
            return normalizedAnswer;
        }
        if (normalizedAnswer.isEmpty()) {
            return "🧠 思考过程:\n" + normalizedReasoning;
        }
        return "🧠 思考过程:\n" + normalizedReasoning + "\n\n▪ " + normalizedAnswer;
    }

    private String preview(String content, int maxLength) {
        if (content == null) {
            return "";
        }
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength) + "...";
    }

    /**
     * 流式输出渲染器，将 reasoning_content 与 content 分区展示。
     *
     * 服务器可能把 reasoning_content 切成多段下发，甚至在 content 开始之后追加 reasoning；
     * 终端是线性的，无法回头修改已写出的文字。渲染策略：
     *
     * 1. 在 content 出现之前，只要 reasoning 有实质内容（非空白），就立刻流式打印在"🧠 思考过程"下
     *    同一次用户输入只打印一次"🧠 思考过程"标题；工具调用后的后续推理继续归在同一块下
     * 2. 仅空白的 reasoning delta 会先暂存，不触发标题——避免出现"空的思考过程"
     * 3. content 一出现就收尾 reasoning 区，用低调标记进入正文并流式输出 content
     * 4. 如果 content 启动之后又收到 reasoning（服务器把思考内容追加在答案之后），
     *    缓冲到 lateReasoning，最终在 finish() 用"🧠 补充思考"标题独立展示，不会污染回复区
     */
    private static final class StreamRenderer implements LlmClient.StreamListener {
        private final Renderer renderer;
        private final PrintStream boundOut;  // null 表示延迟读取 System.out（保持旧测试兼容）
        private final StringBuilder pendingReasoning = new StringBuilder();
        private final StringBuilder visibleReasoning = new StringBuilder();
        private final StringBuilder lateReasoning = new StringBuilder();
        private TerminalMarkdownRenderer reasoningRenderer;
        private TerminalMarkdownRenderer contentRenderer;
        private boolean reasoningHeadingPrinted;
        private boolean reasoningStarted;
        private boolean contentStarted;
        private boolean thinkingQuotePrinted;
        private boolean streamedOutput;

        StreamRenderer() {
            this.renderer = null;
            this.boundOut = null;
        }

        StreamRenderer(PrintStream out) {
            this.renderer = null;
            this.boundOut = out;
        }

        StreamRenderer(Renderer renderer) {
            this.renderer = renderer;
            this.boundOut = renderer == null ? null : renderer.stream();
        }

        private PrintStream out() {
            return boundOut != null ? boundOut : System.out;
        }

        private boolean hasThinkingPanel() {
            return renderer != null && renderer.supportsThinkingPanel();
        }

        private boolean rendersReasoning() {
            return renderer == null || renderer.rendersReasoning();
        }

        private void beginThinking() {
            if (hasThinkingPanel()) {
                renderer.beginThinking("Thinking");
            }
        }

        private void clearThinkingPanel() {
            if (hasThinkingPanel()) {
                renderer.endThinking();
                pendingReasoning.setLength(0);
            }
        }

        @Override
        public void onReasoningDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            if (!rendersReasoning()) {
                return;
            }
            if (contentStarted) {
                // content 已开始，无法回头；缓冲到"补充思考"
                lateReasoning.append(delta);
                return;
            }
            visibleReasoning.append(delta);
            if (hasThinkingPanel()) {
                pendingReasoning.append(delta);
                if (pendingReasoning.toString().isBlank()) {
                    return;
                }
                renderer.appendThinking(pendingReasoning.toString());
                pendingReasoning.setLength(0);
                reasoningStarted = true;
                return;
            }
            if (!reasoningStarted) {
                pendingReasoning.append(delta);
                if (pendingReasoning.toString().isBlank()) {
                    return;  // 还没攒出实质内容，等
                }
                if (!containsLineBreak(pendingReasoning)) {
                    return;  // 避免先打印一个空标题，等有完整行或迭代切换时再 flush
                }
                printReasoningHeadingIfNeeded();
                reasoningRenderer = newMarkdownRenderer();
                reasoningRenderer.append(pendingReasoning.toString());
                pendingReasoning.setLength(0);
                reasoningStarted = true;
                streamedOutput = true;
            } else {
                if (hasThinkingPanel()) {
                    renderer.appendThinking(delta);
                } else {
                    reasoningRenderer.append(delta);
                }
            }
            out().flush();
        }

        @Override
        public void onContentDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            if (!contentStarted) {
                if (hasThinkingPanel()) {
                    finishThinkingPanelAndPrintQuote();
                } else if (reasoningStarted && reasoningRenderer != null) {
                    reasoningRenderer.finish();
                    out().println();
                } else if (pendingReasoning.length() > 0 && !pendingReasoning.toString().isBlank()) {
                    printReasoningHeadingIfNeeded();
                    TerminalMarkdownRenderer r = newMarkdownRenderer();
                    r.append(pendingReasoning.toString());
                    r.finish();
                    out().println();
                    pendingReasoning.setLength(0);
                    reasoningStarted = true;
                }
                printAnswerDivider();
                out().print(AnsiStyle.answerMarker() + " ");
                contentRenderer = newMarkdownRenderer();
                contentStarted = true;
                streamedOutput = true;
            }
            contentRenderer.append(delta);
            if (renderer != null) {
                renderer.appendAssistantContentDelta(delta);
            }
            out().flush();
        }

        private boolean hasStreamedOutput() {
            return streamedOutput;
        }

        private void resetBetweenIterations() {
            if (hasThinkingPanel()) {
                finishThinkingPanelAndPrintQuote();
            }
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
                reasoningRenderer = null;
            } else if (!hasThinkingPanel()) {
                flushPendingReasoning();
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
                contentRenderer = null;
            }
            if (renderer != null) {
                renderer.finishAssistantContent();
            }
            String late = lateReasoning.toString().trim();
            if (rendersReasoning() && !late.isEmpty()) {
                out().println();
                out().println(AnsiStyle.heading("🧠 补充思考"));
                TerminalMarkdownRenderer r = newMarkdownRenderer();
                r.append(late);
                r.finish();
                lateReasoning.setLength(0);
                streamedOutput = true;
            }
            pendingReasoning.setLength(0);
            visibleReasoning.setLength(0);
            reasoningStarted = false;
            contentStarted = false;
            thinkingQuotePrinted = false;
            if (streamedOutput) {
                out().println();
            }
        }

        private void finish() {
            if (hasThinkingPanel()) {
                finishThinkingPanelAndPrintQuote();
            }
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
            } else if (!hasThinkingPanel()) {
                flushPendingReasoning();
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
            }
            if (renderer != null) {
                renderer.finishAssistantContent();
            }
            String late = lateReasoning.toString().trim();
            if (rendersReasoning() && !late.isEmpty()) {
                out().println();
                out().println(AnsiStyle.heading("🧠 补充思考"));
                TerminalMarkdownRenderer r = newMarkdownRenderer();
                r.append(late);
                r.finish();
                lateReasoning.setLength(0);
                streamedOutput = true;
            }
            if (streamedOutput) {
                out().println();
            }
        }

        private boolean containsLineBreak(CharSequence content) {
            for (int i = 0; i < content.length(); i++) {
                char ch = content.charAt(i);
                if (ch == '\n' || ch == '\r') {
                    return true;
                }
            }
            return false;
        }

        private void flushPendingReasoning() {
            String pending = pendingReasoning.toString();
            if (pending.isBlank()) {
                pendingReasoning.setLength(0);
                return;
            }
            printReasoningHeadingIfNeeded();
            TerminalMarkdownRenderer renderer = newMarkdownRenderer();
            renderer.append(pending);
            renderer.finish();
            pendingReasoning.setLength(0);
            streamedOutput = true;
        }

        private TerminalMarkdownRenderer newMarkdownRenderer() {
            if (renderer != null) {
                return new TerminalMarkdownRenderer(out(), renderer::terminalColumns);
            }
            return new TerminalMarkdownRenderer(out());
        }

        private void finishThinkingPanelAndPrintQuote() {
            if (!hasThinkingPanel()) {
                return;
            }
            if (pendingReasoning.length() > 0 && !pendingReasoning.toString().isBlank()) {
                renderer.appendThinking(pendingReasoning.toString());
            }
            renderer.endThinking();
            pendingReasoning.setLength(0);
        }

        private void printThinkingQuoteIfNeeded() {
            if (thinkingQuotePrinted) {
                return;
            }
            if (!rendersReasoning()) {
                return;
            }
            String reasoning = visibleReasoning.toString()
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
                    .trim();
            if (reasoning.isEmpty()) {
                return;
            }
            out().println(AnsiStyle.thinking("Thinking..."));
            for (String line : reasoning.split("\\R+")) {
                String normalized = line.replaceAll("\\s+", " ").trim();
                if (!normalized.isEmpty()) {
                    out().println(AnsiStyle.subtle("│ " + normalized));
                }
            }
            out().println();
            thinkingQuotePrinted = true;
            streamedOutput = true;
        }

        /**
         * 思考过程与最终结论之间的分界线。
         *
         * <p>放在 {@code onContentDelta} 里三条分支汇合之后的那一个点上：
         * 无论本轮的思考是走了 thinking 面板、走了流式 reasoning、还是只有一段迟到的
         * pendingReasoning，最终都会落到这里，所以只在这一处打，不会重复也不会漏。</p>
         *
         * <p>只有真的渲染过思考内容才画——没有思考的轮次直接给结论，
         * 上面什么都没有的时候再来一条横线只是噪音。</p>
         */
        private void printAnswerDivider() {
            if (hasThinkingPanel() && !thinkingQuotePrinted) {
                return;
            }
            if (!reasoningStarted && !thinkingQuotePrinted && pendingReasoning.length() == 0) {
                return;
            }
            int columns = renderer == null ? 60 : renderer.terminalColumns();
            // 收在 72 列以内：满宽横线在宽终端上会喧宾夺主，压过它要分隔的内容本身。
            int width = Math.max(24, Math.min(columns - 2, 72));
            out().println();
            out().println(AnsiStyle.subtle("─".repeat(width)));
        }

        private void printReasoningHeadingIfNeeded() {
            if (!reasoningHeadingPrinted) {
                if (!rendersReasoning()) {
                    return;
                }
                out().println(AnsiStyle.heading("🧠 思考过程"));
                reasoningHeadingPrinted = true;
            }
        }
    }
}

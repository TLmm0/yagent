package com.paicli.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.history.ConversationLedger;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmTraceLogger;
import com.paicli.lsp.LspDiagnosticReport;
import com.paicli.memory.ConversationHistoryCompactor;
import com.paicli.context.ContextProfile;
import com.paicli.prompt.PromptAssembler;
import com.paicli.prompt.PromptContext;
import com.paicli.prompt.PromptMode;
import com.paicli.prompt.ProjectMemoryLoader;
import com.paicli.runtime.CancellationContext;
import com.paicli.skill.SkillContextBuffer;
import com.paicli.skill.SkillIndexFormatter;
import com.paicli.skill.SkillRegistry;
import com.paicli.tool.ToolRegistry;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import com.paicli.tool.TurnToolPolicy;
import com.paicli.util.AnsiStyle;
import com.paicli.util.TerminalMarkdownRenderer;
import com.paicli.image.ImageReferenceParser;
import com.paicli.prompt.PromptRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 子代理 - 可配置角色的轻量 Agent
 *
 * 每个 SubAgent 有独立的角色、系统提示词和对话历史，
 * 但共享 LLM 客户端和工具注册表。
 */
public class SubAgent {
    private static final Logger log = LoggerFactory.getLogger(SubAgent.class);
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final String name;
    private final AgentRole role;
    private final LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final List<LlmClient.Message> conversationHistory;
    private Supplier<String> externalContextSupplier = () -> "";
    private SkillRegistry skillRegistry;
    private SkillContextBuffer skillContextBuffer;
    private final ConversationHistoryCompactor historyCompactor;
    private ConversationLedger conversationLedger = ConversationLedger.disabled();
    private TurnToolPolicy turnToolPolicy;
    private final PromptAssembler promptAssembler = PromptAssembler.createDefault();
    /** 非 null 时把这个子 Agent 能看见、能执行的工具限定在集合内；null 表示不限制。 */
    private Set<String> allowedTools;
    private Supplier<AgentBudget> budgetSupplier;

    public SubAgent(String name, AgentRole role, LlmClient llmClient, ToolRegistry toolRegistry) {
        this.name = name;
        this.role = role;
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
        this.conversationHistory = new ArrayList<>();
        this.historyCompactor = new ConversationHistoryCompactor(llmClient);
        this.conversationHistory.add(LlmClient.Message.system(getSystemPrompt()));
    }

    public void setExternalContextSupplier(Supplier<String> externalContextSupplier) {
        this.externalContextSupplier = externalContextSupplier == null ? () -> "" : externalContextSupplier;
        refreshSystemPrompt();
    }

    public void setSkillRegistry(SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
        refreshSystemPrompt();
    }

    public void setSkillContextBuffer(SkillContextBuffer skillContextBuffer) {
        this.skillContextBuffer = skillContextBuffer;
    }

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
                    "subagent", name, "session_attach", conversationHistory.get(0));
        }
    }

    public void setTurnToolPolicy(TurnToolPolicy turnToolPolicy) {
        this.turnToolPolicy = turnToolPolicy;
    }

    /**
     * 限定这个子 Agent 可用的工具。白名单同时作用于两处：发给模型的工具定义只保留集合内的，
     * 模型仍然请求集合外的工具时在执行前就拒掉。
     *
     * <p>递归防护也靠它——白名单里不放 {@code spawn_agent}，子 Agent 就派生不出孙 Agent，
     * 不需要额外的深度计数。</p>
     */
    public void setAllowedTools(Set<String> allowedTools) {
        this.allowedTools = allowedTools == null || allowedTools.isEmpty()
                ? null
                : Set.copyOf(allowedTools);
    }

    /** 覆盖这个子 Agent 的安全阀；不设置时与主 Agent 一样读系统属性。 */
    public void setBudgetSupplier(Supplier<AgentBudget> budgetSupplier) {
        this.budgetSupplier = budgetSupplier;
    }

    /**
     * 根据角色获取系统提示词
     */
    private String getSystemPrompt() {
        return promptAssembler.assemble(promptMode(), PromptContext.builder()
                .projectMemoryContext(buildProjectMemoryContext())
                .externalContext(buildExternalContext())
                .skillIndex(buildSkillIndex())
                .toolsEnabled(llmClient == null || llmClient.supportsTools())
                .build());
    }

    private PromptMode promptMode() {
        return switch (role) {
            case EXPLORER -> PromptMode.SUBAGENT_EXPLORER;
        };
    }

    private void maybeCompactHistory(PrintStream out) {
        if (historyCompactor == null) return;
        ContextProfile profile = toolRegistry == null ? null : toolRegistry.getContextProfile();
        if (profile == null) return;
        int beforeMessages = conversationHistory.size();
        try {
            ConversationHistoryCompactor.Outcome outcome =
                    historyCompactor.compactWhenNeeded(conversationHistory, profile.compressionTriggerTokens());
            if (outcome.changed()) {
                conversationLedger.appendEvent(
                        "compaction",
                        "subagent",
                        name,
                        "automatic",
                        Map.of(
                                "beforeMessages", beforeMessages,
                                "afterMessages", conversationHistory.size()));
                if (out != null) {
                    out.println("📦 [" + name + "] 上下文接近窗口上限，" + outcome.describe() + "。");
                }
            }
        } catch (Exception e) {
            log.warn("[{}] 自动压缩对话历史失败", name, e);
        }
    }

    private String buildSkillIndex() {
        if (skillRegistry == null) return "";
        try {
            return SkillIndexFormatter.format(skillRegistry.enabledSkills());
        } catch (Exception e) {
            log.warn("[{}] 生成 skill 索引失败", name, e);
            return "";
        }
    }

    private void refreshSystemPrompt() {
        if (!conversationHistory.isEmpty()) {
            LlmClient.Message systemMessage = LlmClient.Message.system(getSystemPrompt());
            installSystemPrompt(systemMessage);
            conversationLedger.appendMessage(
                    "subagent", name, "system_prompt_refresh", systemMessage);
        }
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

    private String buildExternalContext() {
        if (!toolRegistry.getContextProfile().mcpResourceIndexEnabled()) {
            return "";
        }
        try {
            String context = externalContextSupplier.get();
            return context == null ? "" : context.trim();
        } catch (Exception e) {
            log.warn("[{}] 生成外部上下文失败", name, e);
            return "";
        }
    }

    private String buildProjectMemoryContext() {
        try {
            return ProjectMemoryLoader.createDefault(Path.of(toolRegistry.getProjectPath())).loadForPrompt();
        } catch (Exception e) {
            log.warn("[{}] 加载 PAI.md 项目记忆失败", name, e);
            return "";
        }
    }

    /**
     * 执行任务，返回结果消息（默认输出到 System.out）
     */
    public AgentMessage execute(AgentMessage task) {
        return execute(task, System.out);
    }

    /**
     * 执行任务并将流式输出写入指定 PrintStream。并发执行时为每个步骤传入独立的 PrintStream，
     * 避免多个 Agent 同时写入 System.out 造成输出交错。
     */
    public AgentMessage execute(AgentMessage task, PrintStream out) {
        TurnToolPolicy activeToolPolicy = turnToolPolicy == null
                ? TurnToolPolicy.forExplicitTask(task.content())
                : turnToolPolicy.fork();
        try {
            return executeWithPolicy(task, out, activeToolPolicy);
        } finally {
            activeToolPolicy.releaseBrowserLease();
        }
    }

    /** Caller-owned branch policy; the same instance may span reviewer retries. */
    AgentMessage executeWithPolicy(AgentMessage task, PrintStream out,
                                   TurnToolPolicy activeToolPolicy) {
        log.info("[{}] 执行来自 {} 的任务: type={}", name, task.fromAgent(), task.type());
        Objects.requireNonNull(activeToolPolicy, "activeToolPolicy");
        pruneHistoricalImagePayloads();
        refreshSystemPrompt();
        String taskContent = SkillContextBuffer.prependTo(skillContextBuffer, task.content());

        // 将任务注入对话
        appendConversationMessage(ImageReferenceParser.userMessage(
                taskContent,
                Path.of(toolRegistry.getProjectPath())), "task_input");

        SubAgentStreamRenderer streamRenderer = new SubAgentStreamRenderer(name, role, out);

        AgentBudget budget = budgetSupplier == null
                ? AgentBudget.fromLlmClient(llmClient)
                : budgetSupplier.get();

        // 与 Agent.java 对称：主退出条件 = LLM 自决，默认不限制轮数；budget 只承担安全阀职责。
        // 收尾闸门用只读变体：子 Agent 的工具白名单里没有写入 / 执行工具，UNVERIFIED_CLAIM 无从谈起，
        // 自检轮对一段摘要来说也不划算。
        CompletionGate completionGate = CompletionGate.readOnlyFromSystemProperties();
        // 与 Agent.java 对称：闸门放行后再问用户配置的 SubagentStop hook，同样有次数上限
        StopHookGate stopHookGate = new StopHookGate(toolRegistry.hooks(), true);
        while (true) {
            // 与 Agent.java 对称：子 Agent 原先完全不查取消状态，用户 Ctrl+C 后
            // 它会一直跑到硬轮数上限才停。
            if (CancellationContext.isCancelled()) {
                log.info("[{}] 探索已取消（发起本轮调用前）", name);
                streamRenderer.finish();
                return AgentMessage.result(name, role, "⏹️ 已取消子 Agent 探索。");
            }
            AgentBudget.ExitReason exitReason = budget.check();
            if (exitReason == AgentBudget.ExitReason.STAGNATION_DETECTED
                    && budget.consumeStagnationNudge()) {
                // 与 Agent.java 对称：首次打转先提醒一次，每次 run 只发一次，再次命中才收尾。
                log.info("[{}] 检测到停滞，先提醒模型一次，再次停滞才收尾", name);
                appendConversationMessage(
                        LlmClient.Message.user(
                                budget.stagnationNudgeInstruction(budget.stagnationWindow())),
                        "stagnation_nudge");
                exitReason = budget.check();
            }
            if (exitReason != AgentBudget.ExitReason.WITHIN_BUDGET) {
                return finalizePartialResult(exitReason, budget, streamRenderer, out);
            }

            budget.beginIteration();

            // 调 LLM 前评估 conversationHistory 是否接近 window 上限；超阈值压缩早期消息为摘要。
            injectPendingLspDiagnostics(out);
            injectLoadedSkills();
            maybeCompactHistory(out);

            try {
                List<LlmClient.Tool> toolDefinitions = shouldUseTools() && llmClient.supportsTools()
                        ? filterAllowedTools(toolRegistry.getToolDefinitions())
                        : null;
                TurnToolPolicy.ToolExposure toolExposure = activeToolPolicy.expose(toolDefinitions);
                // 调用之前记一笔：LLM 卡住时日志里最后一行停在这里，才分得清是在等模型还是在等工具。
                // 2026-10-14 一次子 Agent 无声卡了 3 分钟，日志只停在「executing 3 tool calls」，判断不了卡在哪。
                log.info("[{}] 调用模型: iteration={}, messages={}, tools={}",
                        name, budget.iteration(), conversationHistory.size(),
                        toolExposure.definitions() == null ? 0 : toolExposure.definitions().size());
                LlmClient.ChatResponse response = llmClient.chat(
                        conversationHistory,
                        toolExposure.definitions(),
                        streamRenderer
                );
                LlmTraceLogger.logReasoning(log,
                        "sub-agent name=" + name + " role=" + role + " iteration=" + budget.iteration(),
                        llmClient,
                        response.reasoningContent());

                if (CancellationContext.isCancelled()) {
                    log.info("[{}] 探索已取消（收到模型回复后）", name);
                    streamRenderer.finish();
                    return AgentMessage.result(name, role, "⏹️ 已取消子 Agent 探索。");
                }

                budget.recordTokens(response.inputTokens(), response.outputTokens(), response.cachedInputTokens());

                if (response.hasToolCalls()) {
                    budget.recordToolCalls(response.toolCalls());
                    printToolCalls(out,
                            activeToolPolicy.visibleToolCalls(response.toolCalls(), toolExposure));
                    appendConversationMessage(LlmClient.Message.assistant(
                            response.reasoningContent(),
                            response.content(),
                            response.toolCalls()
                    ), "llm_response");

                    // 在工具执行前 flush 并重置流式渲染器：TerminalMarkdownRenderer 按换行 flush，
                    // 没有换行的 pending 内容会被 HITL 提示"跨过"导致标题错位。
                    streamRenderer.resetBetweenIterations();

                    List<ToolExecutionResult> toolResults = executeToolCalls(
                            response.toolCalls(), activeToolPolicy, toolExposure);
                    for (ToolExecutionResult toolResult : toolResults) {
                        // 与 Agent.java 对称：外部内容包进 untrusted 标签，hook 的补充拼在标签外面
                        appendConversationMessage(
                                LlmClient.Message.tool(toolResult.id(), toolResult.historyContent()),
                                "tool_execution");
                    }
                    appendImageToolMessages(toolResults);
                    continue;
                }

                // 没有工具调用，返回最终结果
                conversationHistory.add(LlmClient.Message.assistant(response.content()));
                conversationLedger.appendMessage(
                        "subagent",
                        name,
                        "llm_response",
                        LlmClient.Message.assistant(
                                response.reasoningContent(),
                                response.content()));

                // 与 Agent.java 对称：放行收尾之前先过一道只看既成事实的客观检查。
                CompletionGate.Decision gateDecision = completionGate.evaluate(
                        CompletionGate.Facts.of(
                                response.content(),
                                budget.invokedToolNames(),
                                // 用全量注册表而不是本轮曝光：子 Agent 只曝光只读白名单，
                                // 模型把白名单外的工具调用写成正文时同样该拦。
                                toolRegistry.getToolDefinitions()));
                if (!gateDecision.accepted()) {
                    log.info("[{}] 收尾闸门拦下结束: rule={}, interventions={}/{}",
                            name, gateDecision.rule(),
                            completionGate.totalInterventions(), completionGate.maxInterventions());
                    // 记哨兵，理由同 Agent.java：无工具轮也继续循环时不记，纯文本对打永远攒不满周期。
                    budget.recordToolCalls(null);
                    appendConversationMessage(
                            LlmClient.Message.user(gateDecision.instruction()),
                            gateDecision.actorTag());
                    streamRenderer.resetBetweenIterations();
                    out.println(AnsiStyle.section(
                            "⚠️ [" + name + "] 收尾检查未通过（" + gateDecision.rule() + "），要求补完"));
                    continue;
                }

                // 与 Agent.java 对称：SubagentStop hook 要求继续时记哨兵、追加说明、接着循环
                StopHookGate.Decision stopDecision = stopHookGate.evaluate(response.content());
                if (stopDecision.continueRun()) {
                    log.info("[{}] SubagentStop hook 要求继续（第 {} 次）: {}",
                            name, stopDecision.continuations(), stopDecision.reason());
                    budget.recordToolCalls(null);
                    appendConversationMessage(LlmClient.Message.user(stopDecision.instruction()), "stop_hook");
                    streamRenderer.resetBetweenIterations();
                    out.println(AnsiStyle.section(
                            "🪝 [" + name + "] SubagentStop hook 要求继续：" + stopDecision.reasonFirstLine()));
                    continue;
                }
                if (stopDecision.limitReached()) {
                    log.info("[{}] SubagentStop hook 仍要求继续，但已继续 {} 次，按上限结束",
                            name, stopDecision.continuations());
                    out.println(AnsiStyle.section("🪝 [" + name + "] SubagentStop hook 仍要求继续，但已经继续了 "
                            + stopDecision.continuations() + " 次（上限），直接结束"));
                }

                streamRenderer.finish();

                // 与 Agent 的 "ReAct run finished" 对称。交互式路径下输出流已接到
                // Renderer.stream()（见 ReadOnlyExplorer.setOutputSupplier），屏幕上看得见轮次；
                // 但非交互入口（微信 / Runtime API / headless / 测试）仍是空流，
                // 那里日志是唯一能拿到轮次分布的地方——而这个分布正是定
                // ReadOnlyExplorer.MAX_ITERATIONS 的依据。
                // 两条日志都含 "run finished" 和 "iterations="，可以用同一条 grep 统计。
                log.info("SubAgent 运行结束（run finished）: name={}, role={}, iterations={}, inputTokens={}, "
                                + "outputTokens={}, cachedInputTokens={}, reasoningChars={}, answerChars={}",
                        name,
                        role,
                        budget.iteration(),
                        budget.totalInputTokens(),
                        budget.totalOutputTokens(),
                        budget.totalCachedInputTokens(),
                        response.reasoningContent() == null ? 0 : response.reasoningContent().length(),
                        response.content() == null ? 0 : response.content().length());

                return AgentMessage.result(name, role, response.content());

            } catch (IOException e) {
                log.error("[{}] 调用模型失败", name, e);
                streamRenderer.finish();
                return AgentMessage.error(name, role, "LLM 调用失败: " + e.getMessage());
            }
        }
    }

    /** 命中显式预算后禁用工具并执行一次最佳努力收尾，保留已经完成的工作。 */
    private AgentMessage finalizePartialResult(
            AgentBudget.ExitReason exitReason,
            AgentBudget budget,
            SubAgentStreamRenderer streamRenderer,
            PrintStream out) {
        String description = budget.describeExit(exitReason);
        log.warn("[{}] 触发安全阀，转入收尾: reason={}, iteration={}, tokens={}/{}",
                name, exitReason, budget.iteration(),
                budget.totalInputTokens() + budget.totalOutputTokens(), budget.tokenBudget());

        appendConversationMessage(
                LlmClient.Message.user(budget.finalizationInstruction(exitReason)),
                "budget_finalization");
        out.println(AnsiStyle.section("⚠️ [" + name + "] 执行预算已触发，正在整理部分结果"));

        try {
            log.info("[{}] 调用模型生成收尾结果: messages={}", name, conversationHistory.size());
            LlmClient.ChatResponse response = llmClient.chat(
                    conversationHistory,
                    List.of(),
                    streamRenderer);
            budget.recordTokens(response.inputTokens(), response.outputTokens(), response.cachedInputTokens());
            String content = response.content() == null ? "" : response.content().trim();
            String partialResult = formatPartialResult(description, content);
            conversationHistory.add(LlmClient.Message.assistant(partialResult));
            conversationLedger.appendMessage(
                    "subagent",
                    name,
                    "budget_finalization_response",
                    LlmClient.Message.assistant(response.reasoningContent(), partialResult));
            streamRenderer.finish();
            return AgentMessage.result(name, role, partialResult);
        } catch (IOException e) {
            log.error("[{}] 安全阀收尾时调用模型失败", name, e);
            streamRenderer.finish();
            return AgentMessage.result(
                    name,
                    role,
                    formatPartialResult(description, "收尾调用失败：" + e.getMessage()));
        }
    }

    private String formatPartialResult(String description, String content) {
        String heading = "⚠️ 部分完成（" + description + "）";
        return content == null || content.isBlank() ? heading : heading + "\n\n" + content;
    }

    /**
     * 执行任务（带上下文注入），用于 Worker 接收额外上下文
     */
    public AgentMessage executeWithContext(AgentMessage task, String context) {
        return executeWithContext(task, context, System.out);
    }

    public AgentMessage executeWithContext(AgentMessage task, String context, PrintStream out) {
        TurnToolPolicy activeToolPolicy = turnToolPolicy == null
                ? TurnToolPolicy.forExplicitTask(task.content())
                : turnToolPolicy.fork();
        try {
            return executeWithContext(task, context, out, activeToolPolicy);
        } finally {
            activeToolPolicy.releaseBrowserLease();
        }
    }

    AgentMessage executeWithContext(AgentMessage task, String context, PrintStream out,
                                    TurnToolPolicy activeToolPolicy) {
        String enrichedContent = task.content();
        if (context != null && !context.isEmpty()) {
            enrichedContent = context + "\n\n当前任务：" + task.content();
        }
        AgentMessage enrichedTask = new AgentMessage(task.fromAgent(), task.fromRole(),
                enrichedContent, task.type());
        return executeWithPolicy(enrichedTask, out, activeToolPolicy);
    }

    /**
     * 检查结果（Reviewer 专用）
     */
    public AgentMessage review(String originalTask, String executionResult) {
        return review(originalTask, executionResult, System.out);
    }

    public AgentMessage review(String originalTask, String executionResult, PrintStream out) {
        String reviewInput = "原始任务：" + originalTask + "\n\n执行结果：\n" + executionResult;
        AgentMessage reviewTask = AgentMessage.task("orchestrator", reviewInput);
        return execute(reviewTask, out);
    }

    /**
     * 清空对话历史（保留系统提示词），用于处理下一个独立任务
     */
    public void clearHistory() {
        LlmClient.Message systemMsg = conversationHistory.get(0);
        conversationLedger.appendEvent(
                "history_clear",
                "subagent",
                name,
                "task_boundary",
                Map.of("discardedViewMessages", Math.max(0, conversationHistory.size() - 1)));
        conversationHistory.clear();
        conversationHistory.add(systemMsg);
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
            conversationLedger.appendEvent(
                    "view_image_prune",
                    "subagent",
                    name,
                    "before_next_task",
                    Map.of("messages", messageCount, "images", imageCount));
            log.info("[{}] 子 Agent 本轮开始前已剥离历史图片: messages={}, images={}",
                    name, messageCount, imageCount);
        }
    }

    /**
     * 只有执行者需要工具；规划者和检查者都只输出分析结果。
     */
    private boolean shouldUseTools() {
        return role == AgentRole.EXPLORER;
    }

    /** 白名单生效时只把集合内的工具定义发给模型。 */
    private List<LlmClient.Tool> filterAllowedTools(List<LlmClient.Tool> definitions) {
        if (allowedTools == null || definitions == null) {
            return definitions;
        }
        return definitions.stream()
                .filter(tool -> allowedTools.contains(tool.name()))
                .toList();
    }

    /**
     * 模型仍然请求了白名单外的工具时，整批都不执行，直接回合成的拒绝结果。
     * 返回 null 表示本批全部合法，交给正常执行路径。
     */
    private List<ToolExecutionResult> denyDisallowedTools(List<ToolInvocation> invocations) {
        if (allowedTools == null) {
            return null;
        }
        List<String> blocked = invocations.stream()
                .map(ToolInvocation::name)
                .filter(toolName -> !allowedTools.contains(toolName))
                .distinct()
                .toList();
        if (blocked.isEmpty()) {
            return null;
        }
        log.warn("[{}] 拦下白名单外的工具: {}", name, blocked);
        return invocations.stream()
                .map(invocation -> new ToolExecutionResult(
                        invocation.id(),
                        invocation.name(),
                        invocation.argumentsJson(),
                        allowedTools.contains(invocation.name())
                                ? "未执行：同一批里有不被允许的工具 " + blocked
                                : "拒绝执行：" + invocation.name()
                                        + " 不在本子 Agent 的工具白名单内，可用工具为 "
                                        + allowedTools.stream().sorted().toList(),
                        0L,
                        false,
                        List.of()))
                .toList();
    }

    private void injectPendingLspDiagnostics(PrintStream out) {
        LspDiagnosticReport report = toolRegistry.flushPendingLspDiagnostics();
        if (report == null || report.isEmpty()) {
            return;
        }
        appendConversationMessage(
                LlmClient.Message.user(report.promptText()),
                "lsp_diagnostics");
        out.println(report.displayText());
        log.info("[{}] 已把 LSP 诊断注入子 Agent 对话", name);
    }

    /**
     * 与 Agent.java 对称。只读探索子 Agent 不接 buffer、白名单里也没有 load_skill，这里对它是空操作；
     * 留着是为了白名单放开 load_skill 的角色不会退回「正文要等下一个任务才出现」。
     */
    private void injectLoadedSkills() {
        String loadedSkills = SkillContextBuffer.drainForInjection(skillContextBuffer);
        if (loadedSkills.isEmpty()) {
            return;
        }
        appendConversationMessage(LlmClient.Message.user(loadedSkills), "skill_injection");
        log.info("[{}] 已把 load_skill 读到的 skill 说明注入子 Agent 对话", name);
    }

    private List<ToolExecutionResult> executeToolCalls(List<LlmClient.ToolCall> toolCalls,
                                                       TurnToolPolicy activeToolPolicy,
                                                       TurnToolPolicy.ToolExposure toolExposure) {
        List<ToolInvocation> invocations = new ArrayList<>();
        for (LlmClient.ToolCall toolCall : toolCalls) {
            String toolName = toolCall.name();
            String toolArgs = toolCall.arguments();
            log.info("[{}] 调度工具: {}", name, toolName);
            log.debug("[{}] 工具参数 [{}]: {}", name, toolName, toolArgs);
            invocations.add(new ToolInvocation(toolCall.id(), toolName, toolArgs));
        }

        if (invocations.size() > 1) {
            log.info("[{}] 并行执行 {} 个工具调用", name, invocations.size());
        }
        List<ToolExecutionResult> denied = denyDisallowedTools(invocations);
        if (denied != null) {
            return denied;
        }
        return activeToolPolicy.execute(toolRegistry, invocations, toolExposure);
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
        conversationHistory.add(message);
        conversationLedger.appendMessage("subagent", name, source, message);
    }

    private static void printToolCalls(PrintStream out, List<LlmClient.ToolCall> toolCalls) {
        Map<String, List<LlmClient.ToolCall>> grouped = new LinkedHashMap<>();
        for (LlmClient.ToolCall tc : toolCalls) {
            grouped.computeIfAbsent(tc.name(), k -> new ArrayList<>()).add(tc);
        }
        for (var group : grouped.entrySet()) {
            String toolName = group.getKey();
            List<LlmClient.ToolCall> calls = group.getValue();
            out.println(AnsiStyle.subtle("  " + toolLabel(toolName, calls.size())));
            for (LlmClient.ToolCall tc : calls) {
                String detail = extractKeyParam(toolName, tc.arguments());
                if (!detail.isEmpty()) {
                    out.println(AnsiStyle.subtle("    └ " + detail));
                }
            }
        }
    }

    private static String toolLabel(String toolName, int count) {
        return switch (toolName) {
            case "read_file" -> "📖 读取 " + count + " 个文件";
            case "write_file" -> "✏️ 写入 " + count + " 个文件";
            case "edit_file" -> "✏️ 修改 " + count + " 个文件";
            case "list_dir" -> "📂 列出 " + count + " 个目录";
            case "execute_command" -> "⚡ 执行 " + count + " 条命令";
            case "create_project" -> "🏗️ 创建 " + count + " 个项目";
            case "web_search" -> "🌐 联网搜索 " + count + " 次";
            case "web_fetch" -> "📰 抓取 " + count + " 个网页";
            case "save_memory" -> "💾 保存长期记忆 " + count + " 条";
            default -> toolName != null && toolName.startsWith("mcp__")
                    ? formatMcpLabel(toolName, count)
                    : "🔧 " + toolName + " × " + count;
        };
    }

    private static String formatMcpLabel(String toolName, int count) {
        String[] parts = toolName.split("__", 3);
        String display = parts.length == 3 ? parts[1] + "." + parts[2] : toolName;
        return count == 1
                ? "🔌 调用 MCP 工具 " + display
                : "🔌 调用 MCP 工具 " + display + " × " + count;
    }

    private static String extractKeyParam(String toolName, String argsJson) {
        try {
            JsonNode node = JSON_MAPPER.readTree(argsJson);
            String key = switch (toolName) {
                case "read_file", "write_file", "edit_file", "list_dir" -> "path";
                case "execute_command" -> "command";
                case "create_project" -> "name";
                case "web_search" -> "query";
                case "web_fetch" -> "url";
                case "save_memory" -> "fact";
                default -> null;
            };
            if (key == null) {
                return argsJson.length() > 80 ? argsJson.substring(0, 77) + "..." : argsJson;
            }
            String value = node.path(key).asText("");
            if (value.length() > 80) {
                value = value.substring(0, 77) + "...";
            }
            return value;
        } catch (Exception e) {
            return argsJson.length() > 80 ? argsJson.substring(0, 77) + "..." : argsJson;
        }
    }

    public String getName() {
        return name;
    }

    public AgentRole getRole() {
        return role;
    }

    /**
     * SubAgent 流式渲染器，分区展示 reasoning_content 与 content。
     *
     * 与 {@link com.paicli.agent.Agent.StreamRenderer} 使用同一策略应对
     * "content 开始后又追加 reasoning"的场景：迟到的 reasoning 会被累积到 lateReasoning，
     * 在 finish() 时以"🧠 补充思考"独立展示，避免混入结果区。
     */
    private static final class SubAgentStreamRenderer implements LlmClient.StreamListener {
        private final String agentName;
        private final AgentRole role;
        private final PrintStream out;
        private final StringBuilder pendingReasoning = new StringBuilder();
        private final StringBuilder lateReasoning = new StringBuilder();
        private TerminalMarkdownRenderer reasoningRenderer;
        private TerminalMarkdownRenderer contentRenderer;
        private boolean reasoningStarted;
        private boolean contentStarted;
        private boolean streamedOutput;

        private SubAgentStreamRenderer(String agentName, AgentRole role, PrintStream out) {
            this.agentName = agentName;
            this.role = role;
            this.out = out;
        }

        @Override
        public void onReasoningDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            if (contentStarted) {
                lateReasoning.append(delta);
                return;
            }
            if (!reasoningStarted) {
                pendingReasoning.append(delta);
                if (pendingReasoning.toString().isBlank()) {
                    return;
                }
                out.println(AnsiStyle.heading("🧠 " + reasoningLabel() + " [" + agentName + "]"));
                reasoningRenderer = new TerminalMarkdownRenderer(out);
                reasoningRenderer.append(pendingReasoning.toString());
                pendingReasoning.setLength(0);
                reasoningStarted = true;
                streamedOutput = true;
            } else {
                reasoningRenderer.append(delta);
            }
            out.flush();
        }

        @Override
        public void onContentDelta(String delta) {
            if (delta == null || delta.isEmpty()) {
                return;
            }
            if (!contentStarted) {
                if (reasoningStarted && reasoningRenderer != null) {
                    reasoningRenderer.finish();
                    out.println();
                } else if (pendingReasoning.length() > 0 && !pendingReasoning.toString().isBlank()) {
                    // 实质 reasoning 尚未流出就被 content 打断：先补打思考过程再切到结果
                    out.println(AnsiStyle.heading("🧠 " + reasoningLabel() + " [" + agentName + "]"));
                    TerminalMarkdownRenderer r = new TerminalMarkdownRenderer(out);
                    r.append(pendingReasoning.toString());
                    r.finish();
                    out.println();
                    pendingReasoning.setLength(0);
                    reasoningStarted = true;
                }
                out.println(AnsiStyle.section("🤖 " + contentLabel() + " [" + agentName + "]"));
                contentRenderer = new TerminalMarkdownRenderer(out);
                contentStarted = true;
                streamedOutput = true;
            }
            contentRenderer.append(delta);
            out.flush();
        }

        private String reasoningLabel() {
            return switch (role) {
                case EXPLORER -> "探索思考";
            };
        }

        private String contentLabel() {
            return switch (role) {
                // EXPLORER 可能先叙述再调工具，用"输出"而不是"结果"，避免暗示已经完成。
                case EXPLORER -> "探索输出";
            };
        }

        /**
         * 在两次迭代（通常是 tool-call 分支）之间调用：收尾当前渲染器并重置状态，
         * 让下一轮迭代的 reasoning/content 能重新打印各自的标题。
         */
        private void resetBetweenIterations() {
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
                reasoningRenderer = null;
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
                contentRenderer = null;
            }
            String late = lateReasoning.toString().trim();
            if (!late.isEmpty()) {
                out.println();
                out.println(AnsiStyle.heading("🧠 补充思考 [" + agentName + "]"));
                TerminalMarkdownRenderer r = new TerminalMarkdownRenderer(out);
                r.append(late);
                r.finish();
                lateReasoning.setLength(0);
                streamedOutput = true;
            }
            pendingReasoning.setLength(0);
            reasoningStarted = false;
            contentStarted = false;
            if (streamedOutput) {
                out.println();
            }
        }

        private void finish() {
            if (reasoningRenderer != null) {
                reasoningRenderer.finish();
            }
            if (contentRenderer != null) {
                contentRenderer.finish();
            }
            String late = lateReasoning.toString().trim();
            if (!late.isEmpty()) {
                out.println();
                out.println(AnsiStyle.heading("🧠 补充思考 [" + agentName + "]"));
                TerminalMarkdownRenderer r = new TerminalMarkdownRenderer(out);
                r.append(late);
                r.finish();
                lateReasoning.setLength(0);
                streamedOutput = true;
            }
            if (streamedOutput) {
                out.println("\n");
            }
        }
    }
}

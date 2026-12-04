package com.paicli.agent;

import com.paicli.prompt.PromptMode;
import com.paicli.runtime.CancellationContext;
import com.paicli.tool.ExpandedInput;
import com.paicli.tool.SubmittedInput;
import com.paicli.prompt.PromptRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * /plan 模式：先只读探索、写出计划，用户批准后由同一个 Agent 带上全部工具执行。
 *
 * <p>这里原来是独立的 Plan-and-Execute：规划器先出一份 DAG，再逐个子任务执行。换掉它有两个原因。
 * 一是规划器调模型时不带工具，等于没看代码就定计划，对不熟的代码库经常对不上；
 * 二是它是第三条执行路径，主循环每加一样东西都要再复制一份，已经出现过不一致。</p>
 *
 * <p>现在两个阶段都是同一个 {@link Agent} 的普通 run，区别只在 {@link Agent.RunScope}：
 * 规划阶段只能调只读工具，执行阶段不限。停滞检测、收尾闸门、上下文压缩、记忆、技能和 ESC 取消全部复用；
 * 计划和执行在同一段对话里，执行完继续追问也接得上。两个阶段发给模型的工具列表完全一样，
 * 白名单外的工具是在调用时拒绝的：换工具列表会让提示词缓存从开头整段失效。</p>
 *
 * <p>规划阶段模型可能需要先问清楚需求。这时它的回复以 {@link #CLARIFICATION_MARKER} 单独一行结尾，
 * 这里就不弹审阅（没有计划可批），记下 {@link PendingClarification} 交给入口；用户下一条输入是回答，
 * 入口调 {@link #resume} 带着回答接着只读规划。</p>
 */
public final class PlanModeRunner {
    private static final Logger log = LoggerFactory.getLogger(PlanModeRunner.class);

    /**
     * 规划阶段可用的工具：只读的代码探索、只读子 Agent、读取记忆和技能、联网查资料。
     *
     * <p>不给的：写入和执行类、MCP（动态注册，本地判断不了某个 tool 会不会改东西）、浏览器、
     * 写记忆、回滚。联网工具调用时仍受 TurnToolPolicy 的 URL 来源检查。</p>
     */
    public static final Set<String> PLANNING_TOOLS = planningTools();

    /**
     * 规划阶段调白名单外的工具时回给模型的话。要说清是哪条限制、现在该做什么，否则模型会原样重试。
     * 点名只读命令：工具列表里看得到 execute_command，模型最容易拿它跑 ls、git log。
     */
    static final String OUT_OF_SCOPE_REASON = PromptRepository.renderBuiltinRequired("plan/out-of-scope.md",
            Map.of("tools", String.join("、", new TreeSet<>(PLANNING_TOOLS))));

    static final Agent.RunScope PLANNING_SCOPE = new Agent.RunScope(PLANNING_TOOLS, OUT_OF_SCOPE_REASON);
    /**
     * 执行阶段不限工具。这一轮发给模型的是内部的「按计划执行」指令，不是用户新提交的输入，
     * 不触发 UserPromptSubmit hook——用户的原文在规划那一轮已经过过一次了。
     */
    static final Agent.RunScope EXECUTION_SCOPE = Agent.RunScope.DEFAULT.withoutUserPromptHooks();

    static final String CANCELED_MESSAGE = "⏹️ 已取消本次计划执行。";
    static final String EMPTY_PLAN_MESSAGE = "⚠️ 规划阶段没有产出计划，没有执行任何改动。";
    static final String AWAITING_ANSWER_MESSAGE = "💬 回答上面的问题后接着规划，目前没有改动任何东西。";

    /**
     * 规划阶段要先问用户时，回复最后单独一行写它（约定写在 prompts/modes/plan.md）。
     *
     * <p>靠模型显式标出来，而不是看回复里有没有问号：计划里本来就会写「拿不准的地方」，
     * 按问号判断会把正常计划当成提问，审阅就再也弹不出来。模型忘了写标记时退回原来的行为——
     * 照常弹审阅，用户按 I 回答问题也能接着规划。</p>
     */
    static final String CLARIFICATION_MARKER = "【待确认】";

    static final String EXECUTE_INSTRUCTION = PromptRepository.loadBuiltinRequired("plan/execute.md");

    @FunctionalInterface
    public interface ReviewHandler {
        /** 计划已经展示给用户之后调用；{@code planText} 是规划阶段交付的计划全文。 */
        ReviewDecision review(String goal, String planText) throws IOException;
    }

    public enum ReviewAction {
        EXECUTE,
        SUPPLEMENT,
        CANCEL
    }

    public record ReviewDecision(ReviewAction action, String feedback) {
        public static ReviewDecision execute() {
            return new ReviewDecision(ReviewAction.EXECUTE, null);
        }

        public static ReviewDecision supplement(String feedback) {
            return new ReviewDecision(ReviewAction.SUPPLEMENT, feedback);
        }

        public static ReviewDecision cancel() {
            return new ReviewDecision(ReviewAction.CANCEL, null);
        }
    }

    /**
     * 规划停在提问上时，接着规划要用的东西：原任务，以及到目前为止用户亲手输入的全部原文
     * （工具策略只认它，原任务里给过的 URL 回答之后仍然可以访问）。由入口保存，下一条输入交给 {@link #resume}。
     */
    public record PendingClarification(String goal, SubmittedInput policyInput) {
        public PendingClarification {
            goal = goal == null ? "" : goal;
            policyInput = policyInput == null ? SubmittedInput.of("") : policyInput;
        }
    }

    private final Agent agent;
    private final ReviewHandler reviewHandler;
    private final PrintStream out;
    private final String planningInstruction;
    /** 工作线程写、入口在任务结束后读。 */
    private volatile PendingClarification pendingClarification;

    public PlanModeRunner(Agent agent, ReviewHandler reviewHandler, PrintStream out) {
        this(agent, reviewHandler, out,
                PromptRepository.createDefault().loadRequired(PromptMode.PLAN.resourcePath()));
    }

    PlanModeRunner(Agent agent, ReviewHandler reviewHandler, PrintStream out, String planningInstruction) {
        this.agent = Objects.requireNonNull(agent, "agent");
        this.reviewHandler = reviewHandler == null ? (goal, plan) -> ReviewDecision.execute() : reviewHandler;
        this.out = out == null ? deferredSystemOut() : out;
        this.planningInstruction = planningInstruction == null ? "" : planningInstruction.trim();
    }

    public String run(String task) {
        SubmittedInput submitted = SubmittedInput.of(task);
        return run(ExpandedInput.sameAs(submitted), submitted);
    }

    /**
     * @param task      展开过 @mention 的任务正文，发给模型
     * @param submitted 用户亲手输入的原文，工具策略只认它
     */
    public String run(ExpandedInput task, SubmittedInput submitted) {
        pendingClarification = null;
        String goal = task.text();
        out.println("📋 计划模式：先只读探索代码并写出计划，你批准后再执行。\n");
        String planningResult = agent.run(
                ExpandedInput.of(planningRequest(goal)), submitted, PLANNING_SCOPE);
        return reviewAndExecute(goal, submitted, planningResult);
    }

    public String resume(PendingClarification pending, String answer) {
        SubmittedInput submitted = SubmittedInput.of(answer);
        return resume(pending, ExpandedInput.sameAs(submitted), submitted);
    }

    /**
     * 上一次规划停在提问上，用户这条输入是回答：带着回答接着只读规划，有了计划再进审阅。
     *
     * @param answer          展开过 @mention 的回答正文，发给模型
     * @param submittedAnswer 用户亲手输入的回答原文
     */
    public String resume(PendingClarification pending, ExpandedInput answer, SubmittedInput submittedAnswer) {
        Objects.requireNonNull(pending, "pending");
        pendingClarification = null;
        // 回答也是用户亲手敲的，可以合法地扩充策略输入
        SubmittedInput policyInput = SubmittedInput.of(
                pending.policyInput().text() + "\n用户回答：" + submittedAnswer.text());
        out.println("📋 收到回答，继续只读规划。\n");
        String planningResult = agent.run(
                ExpandedInput.of(answerRequest(answer.text())), policyInput, PLANNING_SCOPE);
        return reviewAndExecute(pending.goal(), policyInput, planningResult);
    }

    /** 最近一次 {@link #run} / {@link #resume} 停在提问上时非空，入口据此把下一条输入当成回答。 */
    public PendingClarification pendingClarification() {
        return pendingClarification;
    }

    private String reviewAndExecute(String goal, SubmittedInput submitted, String firstPlanningResult) {
        String planningResult = firstPlanningResult;
        SubmittedInput policyInput = submitted;
        while (true) {
            String planText = agent.lastFinalContent();
            if (planText == null || CancellationContext.isCancelled()) {
                // 被取消或模型调用失败：Agent 的返回值已经说明了情况，不进审阅
                return planningResult;
            }
            if (planText.isBlank()) {
                return EMPTY_PLAN_MESSAGE;
            }
            if (needsClarification(planText)) {
                // 这一轮交的是问题不是计划，没有东西可批，等用户下一条输入回答
                log.info("Planning paused for clarification");
                pendingClarification = new PendingClarification(goal, policyInput);
                return AWAITING_ANSWER_MESSAGE;
            }

            ReviewDecision decision;
            try {
                decision = reviewHandler.review(goal, planText);
            } catch (IOException e) {
                log.warn("Plan review failed", e);
                return "❌ 计划审阅失败: " + e.getMessage();
            }
            ReviewAction action = decision == null ? ReviewAction.EXECUTE : decision.action();
            String feedback = decision == null || decision.feedback() == null ? "" : decision.feedback().trim();
            if (action == ReviewAction.CANCEL) {
                log.info("Plan canceled at review");
                return CANCELED_MESSAGE;
            }
            if (action == ReviewAction.EXECUTE || feedback.isEmpty()) {
                log.info("Plan approved; executing with full tools");
                out.println("▶️ 计划已批准，开始执行。\n");
                return agent.run(ExpandedInput.of(EXECUTE_INSTRUCTION), policyInput, EXECUTION_SCOPE);
            }

            log.info("Plan supplemented at review; replanning");
            out.println("📝 已收到补充要求，正在重新规划...\n");
            // 补充要求也是用户亲手敲的，可以合法地扩充策略输入
            policyInput = SubmittedInput.of(policyInput.text() + "\n补充要求：" + feedback);
            planningResult = agent.run(
                    ExpandedInput.of(revisionRequest(feedback)), policyInput, PLANNING_SCOPE);
        }
    }

    private String planningRequest(String goal) {
        return PromptRepository.renderBuiltinRequired("plan/request.md",
                Map.of("planningInstruction", planningInstruction, "goal", goal));
    }

    /** 说明在开头再给一遍：第一次给的那条可能已经被压缩进摘要。 */
    private String revisionRequest(String feedback) {
        return PromptRepository.renderBuiltinRequired("plan/revise.md",
                Map.of("planningInstruction", planningInstruction, "feedback", feedback));
    }

    /** 说明同样再给一遍，理由见 {@link #revisionRequest}。 */
    private String answerRequest(String answer) {
        return PromptRepository.renderBuiltinRequired("plan/answer.md",
                Map.of("planningInstruction", planningInstruction, "answer", answer));
    }

    /**
     * 回复的最后一个非空行是不是 {@link #CLARIFICATION_MARKER}。只认最后一行，
     * 计划正文里出现「待确认」三个字不算；容忍模型给标记加粗、加反引号、换成半角方括号或跟个句号。
     */
    static boolean needsClarification(String reply) {
        if (reply == null || reply.isBlank()) {
            return false;
        }
        String[] lines = reply.strip().split("\\R");
        String last = lines[lines.length - 1]
                .replaceAll("[\\s*_`>#。.！!]", "")
                .replace('[', '【')
                .replace(']', '】');
        return CLARIFICATION_MARKER.equals(last);
    }

    private static Set<String> planningTools() {
        Set<String> tools = new LinkedHashSet<>(ReadOnlyExplorer.READ_ONLY_TOOLS);
        tools.add("spawn_agent");
        tools.add("recall_memory");
        tools.add("load_skill");
        tools.add("web_search");
        tools.add("web_fetch");
        return Set.copyOf(tools);
    }

    /** 不在构造时抓住 System.out：TUI 在任务运行期间才把它换成捕获流。 */
    private static PrintStream deferredSystemOut() {
        return new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                System.out.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                System.out.write(b, off, len);
            }

            @Override
            public void flush() {
                System.out.flush();
            }
        }, true);
    }
}

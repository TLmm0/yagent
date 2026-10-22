package com.paicli.eval.harness;

import java.util.List;

/**
 * 一道题跑完 N 次之后的结论。
 *
 * <p>{@link Status#ROTTED} 是这套评测最重要的一个设计：定位题的答案键指向本仓库的真实代码，
 * 代码一改，{@code expectedPath} / {@code expectedText} 就可能失效。
 * 如果把这种情况算成「模型没找到」，评测会随着正常开发慢慢变红，
 * 然后被当成噪音关掉——{@code TerminalMarkdownRendererTest} 那条红线就是这么死的。
 * 所以答案键在跑模型<b>之前</b>先对着当前代码校验一次：对不上就报 ROTTED，
 * 明确指向「数据集过期了，去修数据集」，不消耗任何 token，也不污染命中率。</p>
 */
public record CaseOutcome(
        String suite,
        String id,
        String question,
        Status status,
        String note,
        List<Attempt> attempts) {

    public enum Status {
        /** 多数次通过。 */
        PASS,
        /** 多数次未通过——这才是「模型侧退化」的信号。 */
        FAIL,
        /** 答案键与当前代码对不上：数据集过期，与模型无关。 */
        ROTTED,
        /** 每次都因异常中断，结论未知。 */
        CRASHED,
        /** 前置条件不满足（缺 Key、缺 javac 等）。 */
        SKIPPED
    }

    /**
     * 单次尝试。{@code detail} 写清楚为什么判过或判不过，报告里直接能看。
     * {@code metrics} 是第二层的原料，判对错时不看它。
     */
    public record Attempt(boolean passed, String detail, long millis,
                          int toolCalls, int rounds, int toolErrors, int stagnationNudges,
                          String toolPath, TurnMetrics metrics, String error,
                          String answer, String transcript) {

        /** 没有 agent run 的尝试（准备工作副本失败、单测里的假数据）用这个，不带回答和对话。 */
        public Attempt(boolean passed, String detail, long millis,
                       int toolCalls, int rounds, int toolErrors, int stagnationNudges,
                       String toolPath, TurnMetrics metrics, String error) {
            this(passed, detail, millis, toolCalls, rounds, toolErrors, stagnationNudges,
                    toolPath, metrics, error, null, null);
        }

        public static Attempt of(boolean passed, String detail, EvalHarness.AgentRun run) {
            Trajectory t = run.trajectory();
            return new Attempt(passed, detail, run.millis(), t.callCount(), t.assistantRounds(),
                    t.toolErrors(), t.stagnationNudges(), t.shortSummary(),
                    run.metrics() == null ? TurnMetrics.EMPTY : run.metrics(), run.error(),
                    run.answer(), run.transcript());
        }

        /**
         * 被测已经答完，是判定那一步自己出了错（裁判交回的分数越界、JSON 坏了）。记成异常而不是未通过：
         * 结论未知，不能算到被测模型头上，也不该在基线对比里报成退化。
         */
        public static Attempt judgeFailed(String detail, EvalHarness.AgentRun run) {
            Attempt a = of(false, detail, run);
            return new Attempt(false, detail, a.millis(), a.toolCalls(), a.rounds(), a.toolErrors(),
                    a.stagnationNudges(), a.toolPath(), a.metrics(), detail, a.answer(), a.transcript());
        }
    }

    /** 这道题的第二层指标：多次采样取中位数。 */
    public TurnMetrics metrics() {
        return TurnMetrics.median(attempts.stream().map(Attempt::metrics).toList());
    }

    public int passCount() {
        return (int) attempts.stream().filter(Attempt::passed).count();
    }

    public boolean counted() {
        return status == Status.PASS || status == Status.FAIL;
    }

    /** 判定规则：多数通过即通过。偶数次打平算不通过——评测宁可偏严。 */
    public static Status majority(List<Attempt> attempts) {
        if (attempts.isEmpty()) {
            return Status.CRASHED;
        }
        if (attempts.stream().allMatch(a -> a.error() != null)) {
            return Status.CRASHED;
        }
        long passed = attempts.stream().filter(Attempt::passed).count();
        return passed * 2 > attempts.size() ? Status.PASS : Status.FAIL;
    }
}

package com.paicli.eval.harness;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 第二层：一次 run 的成本、效率与健康度。
 *
 * <p>第一层回答「对不对」，这里回答「代价多大、过程健不健康」。
 * 两者分开是有意的：命中率全绿但轮数翻倍、token 翻三倍，第一层什么都不会说。</p>
 *
 * <p><b>为什么挂在固定题面上而不是生产日志上</b>：生产里每次任务都不一样，
 * 轮数从 8 涨到 20 绝大部分是因为「这次的活更难」。那种指标看多了只会学会忽略它。
 * 评测集的 25 道题是固定的，同一道题上次 8 轮这次 20 轮，那就是真的退化，
 * 而且能直接点到是哪一题、当时调了什么工具。</p>
 */
public record TurnMetrics(
        long inputTokens,
        long outputTokens,
        long cachedInputTokens,
        String estimatedCost,
        long elapsedMillis,
        long contextPeakTokens,
        long contextWindow,
        int rounds,
        int toolCalls,
        int toolErrors,
        int stagnationNudges,
        int safetyValveFinalizations,
        int roundsBeforeFirstWorkingTool) {

    public static final TurnMetrics EMPTY =
            new TurnMetrics(0, 0, 0, null, 0, 0, 0, 0, 0, 0, 0, 0, Trajectory.NO_TOOL_USE);

    public long totalTokens() {
        return inputTokens + outputTokens;
    }

    /** cache 命中率。input 为 0 时返回 -1 表示无从计算，不要当成 0%。 */
    public double cacheHitRate() {
        return inputTokens <= 0 ? -1 : (double) cachedInputTokens / inputTokens;
    }

    /** 上下文峰值占窗口的比例。窗口未知时返回 -1。 */
    public double contextPressure() {
        return contextWindow <= 0 ? -1 : (double) contextPeakTokens / contextWindow;
    }

    // ----------------------------------------------------------- 聚合

    /**
     * 多次采样取<b>中位数</b>而不是均值。
     *
     * <p>一次网络重试或一次超时就能把均值拉飞，而中位数不受单个离群点影响。
     * 在 repeats=3 这种小样本上，这个差别足以决定一条告警是真是假。</p>
     */
    public static TurnMetrics median(List<TurnMetrics> samples) {
        List<TurnMetrics> valid = samples.stream().filter(m -> m != null && m != EMPTY).toList();
        if (valid.isEmpty()) {
            return EMPTY;
        }
        return new TurnMetrics(
                medianLong(valid, TurnMetrics::inputTokens),
                medianLong(valid, TurnMetrics::outputTokens),
                medianLong(valid, TurnMetrics::cachedInputTokens),
                valid.get(valid.size() / 2).estimatedCost(),
                medianLong(valid, TurnMetrics::elapsedMillis),
                medianLong(valid, TurnMetrics::contextPeakTokens),
                valid.stream().mapToLong(TurnMetrics::contextWindow).max().orElse(0),
                (int) medianLong(valid, m -> m.rounds()),
                (int) medianLong(valid, m -> m.toolCalls()),
                (int) medianLong(valid, m -> m.toolErrors()),
                (int) medianLong(valid, m -> m.stagnationNudges()),
                (int) medianLong(valid, m -> m.safetyValveFinalizations()),
                (int) medianLong(valid, m -> m.roundsBeforeFirstWorkingTool()));
    }

    private interface ToLong {
        long apply(TurnMetrics m);
    }

    private static long medianLong(List<TurnMetrics> samples, ToLong getter) {
        List<Long> values = new ArrayList<>();
        samples.forEach(m -> values.add(getter.apply(m)));
        values.sort(null);
        int size = values.size();
        return size % 2 == 1
                ? values.get(size / 2)
                : Math.round((values.get(size / 2 - 1) + values.get(size / 2)) / 2.0);
    }

    // ----------------------------------------------------------- 漂移

    /**
     * 相对基线的一处显著漂移。
     *
     * <p>判据是<b>相对变化和绝对变化都要够大</b>。只看相对，轮数 2→3 会报成 +50%，
     * 全是噪音；只看绝对，token 从 200k 涨到 210k 会被忽略。两个都要过才报。</p>
     */
    public record Drift(String caseId, String metric, double before, double after, double ratio) {
        public boolean worse() {
            return after > before;
        }

        public String describe() {
            return String.format(Locale.ROOT, "%s %s %s→%s (%+.0f%%)",
                    caseId, metric, fmt(before), fmt(after), (ratio - 1) * 100);
        }

        private static String fmt(double v) {
            return v >= 10000 ? String.format(Locale.ROOT, "%.1fk", v / 1000) : String.valueOf((long) v);
        }
    }

    /**
     * 一个受监控的指标：绝对变化下限 + 相对变化倍数，两个都要过才报。
     *
     * <p><b>阈值是量出来的，不是拍的。</b>同一道题连跑两次（都是 repeats=1），
     * 实测 token 自然波动到过 +59% 和 +92%，耗时波动到过 +54%。
     * 原因是 token 和耗时都被"这次多调了一次工具"放大：多一轮工具结果，
     * 后续每一轮的 input 都跟着涨。所以这两个指标用 2.0 倍，
     * 而轮数和工具调用次数本身是结构性的、波动小，用 1.5 倍。</p>
     *
     * <p>即便如此，{@code repeats=1} 仍然会有假阳性。第二层要读得出信号，
     * repeats 至少 3——中位数能把"偶尔多绕一圈"那次挤掉。</p>
     */
    private record Watched(String name, double floor, double ratio, ToLong getter) {
    }

    private static final List<Watched> WATCHED = List.of(
            new Watched("轮数", 3, 1.5, m -> m.rounds()),
            new Watched("工具调用", 3, 1.5, m -> m.toolCalls()),
            new Watched("token", 2000, 2.0, TurnMetrics::totalTokens),
            new Watched("耗时ms", 10000, 2.0, TurnMetrics::elapsedMillis));

    public static List<Drift> compare(String caseId, TurnMetrics before, TurnMetrics after) {
        List<Drift> drifts = new ArrayList<>();
        if (before == null || after == null || before == EMPTY || after == EMPTY) {
            return drifts;
        }
        for (Watched watched : WATCHED) {
            double b = watched.getter().apply(before);
            double a = watched.getter().apply(after);
            if (b <= 0 || Math.abs(a - b) < watched.floor()) {
                continue;
            }
            double ratio = a / b;
            if (ratio >= watched.ratio() || ratio <= 1 / watched.ratio()) {
                drifts.add(new Drift(caseId, watched.name(), b, a, ratio));
            }
        }
        return drifts;
    }
}

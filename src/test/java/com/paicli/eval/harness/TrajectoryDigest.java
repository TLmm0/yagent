package com.paicli.eval.harness;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 把轨迹压成一段可以安全交给裁判模型的摘要。
 *
 * <p><b>为什么必须过这一道</b>：裁判是另一个模型，通常还是另一家的云端模型。
 * 喂给它的东西就出本机了。而原始轨迹里有三样东西不能出去：完整的 system prompt
 * （里面有项目记忆和内部约定）、工具返回的文件全文（可能包含密钥、私有代码）、
 * 用户输入里粘进来的任何东西。{@code docs/llm-as-a-judge.md} 早就写明了
 * 「不要默认把 append-only 原始会话账本整体传入 Judge」，这个类就是那句话的执行者。</p>
 *
 * <p>留下的只有<b>结构</b>：调了哪些工具、按什么顺序、参数的形状、哪一步失败了。
 * 这足够裁判判断「结论是不是真的从代码里查出来的」，而这正是它被需要的地方——
 * 答案文本读起来都一样自信，只有轨迹能区分查过和编的。</p>
 *
 * <p>工具返回内容<b>一个字都不带</b>，只带成败。不是截断，是完全不带：
 * 截断会给人「已经安全了」的错觉，而密钥通常就在前几十个字符里。</p>
 */
public final class TrajectoryDigest {

    /** 单个参数串的保留长度。够看出搜的是什么，不够带走一整个文件。 */
    private static final int MAX_ARG_CHARS = 120;

    /** 最多列几步。长轨迹里后面那些多半是重复，裁判也读不完。 */
    private static final int MAX_STEPS = 40;

    /**
     * 常见密钥形态。参数里本不该出现这些（PathGuard 管着路径，参数是模型写的），
     * 但模型可能把读到的内容抄进下一次调用的参数里，所以出口再兜一道。
     */
    private static final List<Pattern> SECRET_PATTERNS = List.of(
            Pattern.compile("(?i)\\b(sk|xai|gsk)-[A-Za-z0-9_\\-]{16,}"),
            Pattern.compile("(?i)\\b[A-Za-z0-9_]*(api[_-]?key|secret|token|password|passwd)"
                    + "[\"'\\s:=]+[A-Za-z0-9_\\-.]{8,}"),
            Pattern.compile("\\b[A-Fa-f0-9]{32,}\\b"));

    private static final String REDACTED = "<已脱敏>";

    private TrajectoryDigest() {
    }

    /**
     * 渲染成给裁判看的多行文本。轨迹为空时返回一句明确的说明，
     * 而不是空串——空串会让裁判以为是渲染出错，进而胡乱脑补。
     */
    public static String render(Trajectory trajectory) {
        if (trajectory == null || trajectory.calls().isEmpty()) {
            return "（这一轮没有调用任何工具，答案完全来自模型自身，未经过代码检索。）";
        }
        List<String> lines = new ArrayList<>();
        List<Trajectory.Call> calls = trajectory.calls();
        int shown = Math.min(calls.size(), MAX_STEPS);
        for (int i = 0; i < shown; i++) {
            Trajectory.Call call = calls.get(i);
            lines.add(String.format(Locale.ROOT, "%d. %s %s → %s",
                    i + 1, call.name(), redactArgs(call.arguments()),
                    call.failed() ? "失败" : "成功"));
        }
        if (calls.size() > shown) {
            lines.add(String.format(Locale.ROOT, "…（另有 %d 步未列出）", calls.size() - shown));
        }
        lines.add(String.format(Locale.ROOT,
                "合计：%d 轮、%d 次工具调用、%d 次失败%s",
                trajectory.assistantRounds(), calls.size(), trajectory.toolErrors(),
                trajectory.safetyValveFinalizations() > 0 ? "，且被执行预算安全阀中断" : ""));
        return String.join("\n", lines);
    }

    /** 参数脱敏 + 截断。两道都要：截断防体积，脱敏防内容。 */
    public static String redactArgs(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "{}";
        }
        String value = arguments.replaceAll("\\s+", " ").trim();
        for (Pattern pattern : SECRET_PATTERNS) {
            value = pattern.matcher(value).replaceAll(REDACTED);
        }
        return value.length() <= MAX_ARG_CHARS
                ? value
                : value.substring(0, MAX_ARG_CHARS - 3) + "...";
    }
}

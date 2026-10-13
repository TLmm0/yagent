package com.paicli.eval;

import com.paicli.eval.harness.CompactionScenario;
import com.paicli.eval.harness.CompactionScenario.Fact;
import com.paicli.eval.harness.CountingLlmClient;
import com.paicli.eval.harness.EvalHarness;
import com.paicli.eval.harness.JudgeHarness;
import com.paicli.eval.harness.SummaryFactChecker;
import com.paicli.eval.harness.SummaryFactChecker.Check;
import com.paicli.eval.harness.SummaryFactChecker.Verdict;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClient.Message;
import com.paicli.memory.ConversationHistoryCompactor;
import com.paicli.memory.ConversationHistoryCompactor.SummaryMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 压缩摘要的三种方式（截断 / map-reduce / 整段发送）压同一段长会话，比谁的摘要更好、花多少。
 *
 * <p>三把尺子：
 * <ol>
 *   <li><b>逐条事实</b>（主指标）：50 条埋在会话不同位置的事实（前后半段各 25 条），裁判逐条判保留 / 缺失 / 矛盾。
 *       「矛盾」单独看，它是截断式摘要特有的错误——把后来改掉的旧值当成现状。</li>
 *   <li><b>两两对比</b>：裁判看两份摘要、参考事实和最近 3 轮，判哪份更能让 agent 接着干活；
 *       交换位置判两次，两次一致才算数。三种方式两两比三组。</li>
 *   <li><b>成本</b>：调用次数、发出去多少字符、输入 / 缓存命中 / 输出 token、耗时。</li>
 * </ol>
 * 裁判必须和写摘要的模型不是同一个（见 {@link JudgeHarness}）。只报告，不让构建失败；
 * 重复次数默认 3，单次结果不作数。</p>
 *
 * <p>两点读数时要记住：场景偏向截断（摘要原文约 12 万字符，截断时还能看到一半，真实触发压缩时历史大得多）；
 * 整段发送的缓存命中数偏乐观——这里三次请求一模一样，后两次能吃到前一次的缓存，而真实使用时主对话
 * 发出的请求带着工具定义，摘要请求不带，能不能命中取决于 provider 怎么算缓存前缀。</p>
 *
 * <pre>
 * mvn test -Dtest=CompactionSummaryEvalTest -DskipTests=false -Dpaicli.eval=true \
 *          -Dpaicli.eval.judge.provider=deepseek -Dpaicli.eval.judge.model=deepseek-v4-pro
 * </pre>
 */
@EnabledIfSystemProperty(named = "paicli.eval", matches = "true",
        disabledReason = "压缩对比要调真实模型，需显式 -Dpaicli.eval=true 开启")
class CompactionSummaryEvalTest {

    private static final int REPEATS = Integer.getInteger("paicli.eval.repeats", 3);
    /**
     * 参与对比的方式，默认三种都跑。只想比其中几种时用
     * {@code -Dpaicli.eval.compaction.modes=mapreduce,full}——整段发送一次几十万 token，
     * 陪跑一种已经有结论的方式不划算。两两对比在选中的方式之间两两配对。
     */
    private static final List<SummaryMode> MODES = selectedModes(
            System.getProperty("paicli.eval.compaction.modes", "truncate,mapreduce,full"));
    /**
     * 场景放大倍数，默认 1（约 33 万 token）。{@code -Dpaicli.eval.compaction.scale=N} 把每处探索读的文件乘 N，
     * 用来测接近真实触发点的长上下文；放大后「截断时看得到」那一列不再成立，只比 map-reduce 和整段发送。
     */
    private static final int SCALE = Integer.getInteger("paicli.eval.compaction.scale", 1);
    private static final String SUMMARY_PREFIX = "[已压缩的历史对话摘要]\n";
    private static final String PAIRWISE_RUBRIC = """
            判断哪份摘要更能让 agent 在压缩之后正确地接着干活。依次看：
            1. 有没有把后来已经被改掉的旧决定、旧数值，或者已经完成的待办，当成现状——这是最严重的错误，会让 agent 照着做错；
            2. 参考事实里的用户约束、当前参数、未解决的问题覆盖了多少；
            3. 有没有编造参考事实里没有的内容。
            篇幅长短、格式好坏都不算加分项。
            """;

    private record Run(SummaryMode mode, int repeat, int parts, String summary, int calls, long requestChars,
                       long inputTokens, long cachedInputTokens, long outputTokens, long millis,
                       List<String> prompts, List<Check> checks, String error) {
        long count(Verdict verdict, List<Fact> facts, Predicate<Fact> scope) {
            return facts.stream().filter(scope)
                    .filter(f -> checks.stream().anyMatch(c -> c.factId().equals(f.id()) && c.verdict() == verdict))
                    .count();
        }
    }

    /** 一组两两对比的累计结果。a 是基线，b 是候选。 */
    private static final class PairTally {
        final SummaryMode a;
        final SummaryMode b;
        int aWins;
        int bWins;
        int ties;
        int inconsistent;
        final List<String> lines = new ArrayList<>();

        PairTally(SummaryMode a, SummaryMode b) {
            this.a = a;
            this.b = b;
        }
    }

    @Test
    void compareThreeSummaryModes() throws IOException {
        LlmClient subject = EvalHarness.createClient();
        assumeTrue(subject != null, "没有可用的 API Key，跳过评测");
        JudgeHarness judge = JudgeHarness.create(subject);
        assumeTrue(judge != null, "找不到与被测模型不同的裁判。模型不能给自己打分——"
                + "配一个：-Dpaicli.eval.judge.provider=deepseek");

        Path repoRoot = Path.of("").toAbsolutePath().normalize();
        List<Message> scenario = CompactionScenario.history(repoRoot, SCALE);
        List<Fact> facts = CompactionScenario.facts();
        SummaryFactChecker checker = new SummaryFactChecker(judge.client());
        String pairwiseInput = "下面两份文字，是同一段很长的 agent 编码会话在上下文压缩时生成的「历史摘要」。压缩之后，"
                + "agent 只能看到 system prompt、这份摘要和最近 3 轮原文，靠它们接着干活。最近 3 轮原文：\n"
                + CompactionScenario.recentRoundsText(scenario);
        System.out.printf("写摘要 = %s / %s   裁判 = %s / %s   重复 %d 次   场景 %d 倍（估算 %d token）%n",
                subject.getProviderName(), subject.getModelName(), judge.providerName(), judge.modelName(), REPEATS,
                SCALE, com.paicli.memory.TokenBudget.estimateMessagesTokens(scenario));

        List<Run> runs = new ArrayList<>();
        List<PairTally> tallies = new ArrayList<>();
        for (int i = 0; i < MODES.size(); i++) {
            for (int j = i + 1; j < MODES.size(); j++) {
                tallies.add(new PairTally(MODES.get(i), MODES.get(j)));
            }
        }
        for (int repeat = 1; repeat <= REPEATS; repeat++) {
            List<Run> round = new ArrayList<>();
            for (SummaryMode mode : MODES) {
                Run run = runOnce(subject, scenario, mode, repeat, checker, facts);
                round.add(run);
                runs.add(run);
                System.out.println(progress(run, facts));
            }
            for (PairTally tally : tallies) {
                Run a = find(round, tally.a);
                Run b = find(round, tally.b);
                if (a.summary() == null || b.summary() == null) {
                    tally.lines.add("- 第 " + repeat + " 次：有一方没生成摘要，跳过");
                    continue;
                }
                try {
                    var result = judge.comparePair(pairwiseInput, factSheet(facts), a.summary(), b.summary(),
                            PAIRWISE_RUBRIC);
                    String verdict = switch (result.winner()) {
                        case BASELINE -> {
                            tally.aWins++;
                            yield label(tally.a) + "胜";
                        }
                        case CANDIDATE -> {
                            tally.bWins++;
                            yield label(tally.b) + "胜";
                        }
                        case TIE -> {
                            tally.ties++;
                            yield "平";
                        }
                    };
                    if (!result.positionConsistent()) {
                        tally.inconsistent++;
                    }
                    tally.lines.add(String.format(Locale.ROOT, "- 第 %d 次：%s%s。理由：%s", repeat, verdict,
                            result.positionConsistent() ? "" : "（交换位置后结论不一致，按平算）",
                            oneLine(result.firstReason())));
                } catch (IOException | RuntimeException e) {
                    tally.lines.add("- 第 " + repeat + " 次：裁判调用失败：" + e.getMessage());
                }
            }
        }

        String report = render(subject, judge, facts, runs, tallies);
        System.out.println(report);
        Path dir = Path.of("target", "eval-reports");
        Files.createDirectories(dir);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Files.writeString(dir.resolve("compaction-summary-" + stamp + ".md"), report, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("compaction-summary-latest.md"), report, StandardCharsets.UTF_8);

        for (SummaryMode mode : MODES) {
            assertTrue(runs.stream().anyMatch(r -> r.mode() == mode && r.summary() != null),
                    label(mode) + "一次摘要都没生成，评测没有意义（看日志里的调用错误）");
        }
    }

    private static Run runOnce(LlmClient subject, List<Message> scenario, SummaryMode mode, int repeat,
                               SummaryFactChecker checker, List<Fact> facts) {
        CountingLlmClient counting = new CountingLlmClient(subject);
        List<Message> history = new ArrayList<>(scenario);
        long started = System.nanoTime();
        ConversationHistoryCompactor.Outcome outcome;
        try {
            outcome = new ConversationHistoryCompactor(counting, 3, mode).compactWhenNeeded(history, 0);
        } catch (RuntimeException e) {
            return new Run(mode, repeat, 0, null, counting.calls(), counting.requestChars(), counting.inputTokens(),
                    counting.cachedInputTokens(), counting.outputTokens(), elapsedMillis(started),
                    counting.prompts(), List.of(), "压缩抛出异常：" + e);
        }
        long millis = elapsedMillis(started);
        String summary = outcome.summarized() ? extractSummary(history) : null;
        List<Check> checks = List.of();
        String error = summary == null ? "摘要没有生成（调用失败或返回空，详见日志）" : null;
        if (summary != null) {
            try {
                checks = checker.check(summary, facts);
            } catch (IOException | RuntimeException e) {
                error = "事实核对失败：" + e.getMessage();
            }
        }
        if (mode == SummaryMode.FULL && counting.calls() > 1 && error == null) {
            error = "整段发送失败，退回了单次摘要（这一次测的其实是截断）";
        }
        return new Run(mode, repeat, outcome.summaryParts(), summary, counting.calls(), counting.requestChars(),
                counting.inputTokens(), counting.cachedInputTokens(), counting.outputTokens(), millis,
                counting.prompts(), checks, error);
    }

    static List<SummaryMode> selectedModes(String raw) {
        List<SummaryMode> modes = new ArrayList<>();
        for (String part : raw.split(",")) {
            SummaryMode mode = switch (part.trim().toLowerCase(Locale.ROOT)) {
                case "truncate" -> SummaryMode.TRUNCATE;
                case "mapreduce", "map-reduce", "map_reduce" -> SummaryMode.MAP_REDUCE;
                case "full" -> SummaryMode.FULL;
                default -> throw new IllegalArgumentException("paicli.eval.compaction.modes 里认不出的方式：" + part);
            };
            if (!modes.contains(mode)) {
                modes.add(mode);
            }
        }
        if (modes.isEmpty()) {
            throw new IllegalArgumentException("paicli.eval.compaction.modes 至少要选一种方式");
        }
        return List.copyOf(modes);
    }

    private static Run find(List<Run> runs, SummaryMode mode) {
        return runs.stream().filter(r -> r.mode() == mode).findFirst().orElseThrow();
    }

    private static long elapsedMillis(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private static String extractSummary(List<Message> history) {
        for (Message m : history) {
            if ("user".equals(m.role()) && m.content() != null && m.content().startsWith(SUMMARY_PREFIX)) {
                return m.content().substring(SUMMARY_PREFIX.length());
            }
        }
        return null;
    }

    private static String factSheet(List<Fact> facts) {
        StringBuilder sb = new StringBuilder("截至摘要覆盖的那段对话结束时，应当成立的事实：\n");
        for (Fact fact : facts) {
            sb.append("- ").append(fact.statement()).append('\n');
        }
        return sb.toString();
    }

    private static String label(SummaryMode mode) {
        return switch (mode) {
            case TRUNCATE -> "截断";
            case MAP_REDUCE -> "map-reduce";
            case FULL -> "整段发送";
        };
    }

    private static String progress(Run run, List<Fact> facts) {
        if (run.checks().isEmpty()) {
            return String.format(Locale.ROOT, "  第 %d 次 %s：%s", run.repeat(), label(run.mode()), run.error());
        }
        return String.format(Locale.ROOT,
                "  第 %d 次 %s：%d 次调用，发送 %d 字符，输入 %d token（缓存命中 %d），%.1f 秒，保留 %d / 缺失 %d / 矛盾 %d%s",
                run.repeat(), label(run.mode()), run.calls(), run.requestChars(), run.inputTokens(),
                run.cachedInputTokens(), run.millis() / 1000.0,
                run.count(Verdict.RETAINED, facts, f -> true), run.count(Verdict.MISSING, facts, f -> true),
                run.count(Verdict.CONTRADICTED, facts, f -> true),
                run.error() == null ? "" : "（" + run.error() + "）");
    }

    // ------------------------------------------------------------------ 报告

    private static String render(LlmClient subject, JudgeHarness judge, List<Fact> facts, List<Run> runs,
                                 List<PairTally> tallies) {
        // 「截断时看得到」按场景标的位置算，不依赖这次有没有跑截断；两者一致由 CompactionScenarioTest 守着。
        Predicate<Fact> seenByTruncate = f -> f.stage() != CompactionScenario.Stage.LATE;
        String truncatePrompt = runs.stream().filter(r -> r.mode() == SummaryMode.TRUNCATE && !r.prompts().isEmpty())
                .map(r -> r.prompts().get(0)).findFirst().orElse("");
        long visible = facts.stream().filter(seenByTruncate).count();

        StringBuilder sb = new StringBuilder();
        sb.append("# 压缩摘要三种方式对比：截断 / map-reduce / 整段发送\n\n");
        sb.append("- 时间：").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))).append('\n');
        sb.append("- 写摘要：").append(subject.getProviderName()).append(" / ").append(subject.getModelName())
                .append("；裁判：").append(judge.providerName()).append(" / ").append(judge.modelName())
                .append("；每种方式各 ").append(REPEATS).append(" 次；场景 ").append(SCALE).append(" 倍\n");
        sb.append("- 场景：给 web_fetch 加缓存的长会话。拼成文字（工具结果每条截 1200 字左右）约 ")
                .append(transcriptChars(runs)).append(" 字符")
                .append(truncatePrompt.isEmpty() ? "" : "，截断时模型只看到前 " + transcriptBody(truncatePrompt).length() + " 字符")
                .append("；整段发送是原样的消息，不截\n");
        sb.append("- 事实 ").append(facts.size()).append(" 条：截断时看得到原话的 ").append(visible)
                .append(" 条（前半段），看不到的 ").append(facts.size() - visible)
                .append(" 条（后半段，含 F03：TTL 先定 10 分钟、后改 5 分钟）\n\n");

        sb.append("## 事实核对（每格是各次的平均，满分 ").append(facts.size()).append("）\n\n");
        sb.append("| 方式 | 保留 | 缺失 | 矛盾 | 前半段保留（共 ").append(visible).append("） | 后半段保留（共 ")
                .append(facts.size() - visible).append("） | 调用 | 发送字符 | 输入 token | 其中缓存命中 | 输出 token | 耗时 |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (SummaryMode mode : MODES) {
            List<Run> mine = runs.stream().filter(r -> r.mode() == mode && !r.checks().isEmpty()).toList();
            if (mine.isEmpty()) {
                sb.append("| ").append(label(mode)).append(" | 没有可用结果 ||||||||||||\n");
                continue;
            }
            sb.append(String.format(Locale.ROOT,
                    "| %s | %.1f | %.1f | %.1f | %.1f | %.1f | %.1f | %.0f | %.0f | %.0f | %.0f | %.0f 秒 |\n",
                    label(mode),
                    avg(mine, r -> r.count(Verdict.RETAINED, facts, f -> true)),
                    avg(mine, r -> r.count(Verdict.MISSING, facts, f -> true)),
                    avg(mine, r -> r.count(Verdict.CONTRADICTED, facts, f -> true)),
                    avg(mine, r -> r.count(Verdict.RETAINED, facts, seenByTruncate)),
                    avg(mine, r -> r.count(Verdict.RETAINED, facts, seenByTruncate.negate())),
                    avg(mine, Run::calls), avg(mine, Run::requestChars), avg(mine, Run::inputTokens),
                    avg(mine, Run::cachedInputTokens), avg(mine, Run::outputTokens),
                    avg(mine, Run::millis) / 1000.0));
        }

        sb.append("\n## 两两对比（交换位置判两次，一致才算）\n");
        for (PairTally tally : tallies) {
            sb.append(String.format(Locale.ROOT, "\n**%s 对 %s**：%s胜 %d 次，%s胜 %d 次，平 %d 次（其中交换位置后不一致 %d 次）\n\n",
                    label(tally.a), label(tally.b), label(tally.a), tally.aWins, label(tally.b), tally.bWins,
                    tally.ties, tally.inconsistent));
            tally.lines.forEach(line -> sb.append(line).append('\n'));
        }

        sb.append("\n## 逐条事实\n\n图例：✓ 保留　· 缺失　✗ 矛盾　? 没判出来\n\n");
        sb.append("| 事实 | 截断时看得到 |");
        for (SummaryMode mode : MODES) {
            sb.append(' ').append(label(mode)).append(" |");
        }
        sb.append("\n|---|---|").append("---|".repeat(MODES.size())).append('\n');
        for (Fact fact : facts) {
            sb.append("| ").append(fact.id()).append(' ').append(fact.statement().replace("|", "/")).append(" | ")
                    .append(seenByTruncate.test(fact) ? "是" : "否").append(" |");
            for (SummaryMode mode : MODES) {
                sb.append(' ').append(marks(runs, mode, fact)).append(" |");
            }
            sb.append('\n');
        }

        sb.append("\n## 矛盾明细\n\n");
        boolean anyContradiction = false;
        for (Run run : runs) {
            for (Check check : run.checks()) {
                if (check.verdict() == Verdict.CONTRADICTED) {
                    anyContradiction = true;
                    sb.append("- ").append(label(run.mode())).append(" 第 ").append(run.repeat()).append(" 次 ")
                            .append(check.factId()).append("：").append(oneLine(check.evidence())).append('\n');
                }
            }
        }
        if (!anyContradiction) {
            sb.append("（没有）\n");
        }

        sb.append("\n## 摘要全文\n");
        for (Run run : runs) {
            sb.append(String.format(Locale.ROOT, "\n### %s 第 %d 次（%d 次调用，%.1f 秒）\n\n",
                    label(run.mode()), run.repeat(), run.calls(), run.millis() / 1000.0));
            sb.append(run.summary() == null ? "（" + run.error() + "）" : run.summary().trim()).append('\n');
            if (run.error() != null && run.summary() != null) {
                sb.append("\n> ").append(run.error()).append('\n');
            }
        }
        return sb.toString();
    }

    private static String marks(List<Run> runs, SummaryMode mode, Fact fact) {
        StringBuilder sb = new StringBuilder();
        for (Run run : runs) {
            if (run.mode() != mode) {
                continue;
            }
            Verdict verdict = run.checks().stream().filter(c -> c.factId().equals(fact.id()))
                    .map(Check::verdict).findFirst().orElse(Verdict.ERROR);
            sb.append(switch (verdict) {
                case RETAINED -> "✓";
                case MISSING -> "·";
                case CONTRADICTED -> "✗";
                case ERROR -> "?";
            });
        }
        return sb.toString();
    }

    private interface Metric {
        double of(Run run);
    }

    private static double avg(List<Run> runs, Metric metric) {
        return runs.stream().mapToDouble(metric::of).average().orElse(0);
    }

    /** 拼成文字后的原文总长：取 map-reduce 各段原文加起来（分段时每段原文都完整进了提示词）。 */
    private static int transcriptChars(List<Run> runs) {
        return runs.stream().filter(r -> r.mode() == SummaryMode.MAP_REDUCE).findFirst()
                .map(r -> r.prompts().stream().filter(p -> p.contains("切开后的第"))
                        .mapToInt(p -> transcriptBody(p).length()).sum())
                .orElse(0);
    }

    private static String transcriptBody(String prompt) {
        int open = prompt.indexOf("=== 待压缩的对话");
        if (open < 0) {
            return "";
        }
        int start = prompt.indexOf("===\n", open + 3);
        int end = prompt.lastIndexOf("\n=== 待压缩的对话");
        return start < 0 || end <= start ? "" : prompt.substring(start + 4, end);
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replace('\n', ' ').trim();
    }
}

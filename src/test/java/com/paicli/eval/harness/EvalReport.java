package com.paicli.eval.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 汇总一场评测，落盘成 JSON，并和上一次的结果对比。
 *
 * <p>只打印一张表是不够的：单次跑出来的 82% 说明不了任何事，
 * 有意义的永远是「相对上一次，哪几条从过变成了不过」。
 * 所以报告默认和 {@code target/eval-reports/latest.json} 比，
 * 也可以用 {@code -Dpaicli.eval.baseline=<path>} 指定一个钉死的基线。</p>
 *
 * <p>ROTTED 的条目不进命中率分母。理由见 {@link CaseOutcome}：
 * 数据集过期和模型退化是两种病，混在一个数字里就都治不了。</p>
 */
public final class EvalReport {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final DateTimeFormatter RUN_ID =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    private static final List<CaseOutcome> OUTCOMES =
            Collections.synchronizedList(new ArrayList<>());

    private EvalReport() {
    }

    public static void add(CaseOutcome outcome) {
        OUTCOMES.add(outcome);
    }

    public static boolean isEmpty() {
        return OUTCOMES.isEmpty();
    }

    /**
     * 在 {@code @AfterAll} 里调一次。返回报告文件路径，便于测试断言或 CI 收集。
     *
     * <p>{@code reportName} 把不同层的报告分开存。第一层和第三层跑的是不同的题、
     * 用的是不同的判据，写进同一个 {@code latest.json} 会互相覆盖——
     * 下一次跑第一层时基线里全是第三层的题，于是每一条都显示成「新增」，
     * 退化检测静默失效。</p>
     */
    public static Path flush(String provider, String model, int repeats, String reportName) {
        List<CaseOutcome> outcomes;
        synchronized (OUTCOMES) {
            outcomes = List.copyOf(OUTCOMES);
        }
        if (outcomes.isEmpty()) {
            return null;
        }

        Map<CaseOutcome.Status, Integer> tally = new LinkedHashMap<>();
        for (CaseOutcome.Status status : CaseOutcome.Status.values()) {
            tally.put(status, 0);
        }
        outcomes.forEach(o -> tally.merge(o.status(), 1, Integer::sum));

        int counted = tally.get(CaseOutcome.Status.PASS) + tally.get(CaseOutcome.Status.FAIL);
        double passRate = counted == 0 ? 0.0 : (double) tally.get(CaseOutcome.Status.PASS) / counted;

        // 基线必须在写盘之前读：latest.json 就是上一次的结果，
        // 先写后读等于拿本次结果和自己比，永远显示「无退化」。
        currentProvider = provider == null ? "" : provider;
        currentModel = model == null ? "" : model;
        currentReport = reportName == null || reportName.isBlank() ? "eval" : reportName;
        Baseline baseline = readBaseline();

        printTable(outcomes, tally, counted, passRate, provider, model, repeats);
        printMetrics(outcomes);

        Path reportPath = writeJson(outcomes, tally, counted, passRate, provider, model, repeats);
        compareWithBaseline(outcomes, baseline);
        return reportPath;
    }

    /** 测试之间要隔离时用（同一个 JVM 里跑多轮）。 */
    public static void reset() {
        OUTCOMES.clear();
    }

    // ---------------------------------------------------------------- 终端表

    private static void printTable(List<CaseOutcome> outcomes,
                                   Map<CaseOutcome.Status, Integer> tally,
                                   int counted, double passRate,
                                   String provider, String model, int repeats) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n").append("=".repeat(96)).append("\n");
        sb.append(String.format(Locale.ROOT,
                "%s   provider=%s  model=%s  每题跑 %d 次取多数%n",
                tableTitle(currentReport), provider, model, repeats));
        sb.append("=".repeat(96)).append("\n");
        sb.append(String.format(Locale.ROOT, "%-8s %-34s %-7s %-6s %s%n",
                "SUITE", "CASE", "STATUS", "N/N", "轨迹 / 说明"));
        sb.append("-".repeat(96)).append("\n");

        String currentSuite = null;
        for (CaseOutcome o : outcomes) {
            if (!o.suite().equals(currentSuite)) {
                currentSuite = o.suite();
            }
            sb.append(String.format(Locale.ROOT, "%-8s %-34s %-7s %-6s %s%n",
                    o.suite(), truncate(o.id(), 34), glyph(o.status()),
                    o.attempts().isEmpty() ? "-" : o.passCount() + "/" + o.attempts().size(),
                    truncate(rowNote(o), 44)));
        }

        sb.append("-".repeat(96)).append("\n");
        sb.append(String.format(Locale.ROOT,
                "命中率 %.1f%% (%d/%d)   通过 %d  失败 %d  数据集过期 %d  异常 %d  跳过 %d%n",
                passRate * 100, tally.get(CaseOutcome.Status.PASS), counted,
                tally.get(CaseOutcome.Status.PASS), tally.get(CaseOutcome.Status.FAIL),
                tally.get(CaseOutcome.Status.ROTTED), tally.get(CaseOutcome.Status.CRASHED),
                tally.get(CaseOutcome.Status.SKIPPED)));

        if (tally.get(CaseOutcome.Status.ROTTED) > 0) {
            sb.append("⚠ 有条目标记为数据集过期：答案键指向的代码已改，去修 "
                    + "src/test/resources/eval/ 下的数据集，不要当成模型退化。\n");
        }
        sb.append("=".repeat(96)).append("\n");
        System.out.print(sb);
    }

    /**
     * 表头写明是哪一层。第三层也印这张表，2026-10-19 之前一律写「第一层评测结果」，
     * 跑完第三层只看得到「第一层」「第二层」两张表，看起来就像第三层没出报告。
     */
    public static String tableTitle(String reportName) {
        String name = reportName == null ? "" : reportName;
        if (name.startsWith("layer3")) {
            return "第三层评测结果（LLM 裁判打分）";
        }
        if (name.startsWith("layer1")) {
            return "第一层评测结果";
        }
        return "评测结果";
    }

    /**
     * 表格最后一列。通过的题印轨迹就够了，但第三层的结论就是裁判给的分，印轨迹等于把结论藏起来，
     * 所以 judge 套件过不过都印判定。判定可能是多行（第三层后面跟着各维度的分），表格里只放第一行。
     */
    public static String rowNote(CaseOutcome o) {
        if (o.status() == CaseOutcome.Status.PASS && !"judge".equals(o.suite())) {
            return o.attempts().isEmpty() ? "" : o.attempts().get(0).toolPath();
        }
        String detail = o.note() != null && !o.note().isBlank()
                ? o.note()
                : (o.attempts().isEmpty() ? "" : o.attempts().get(0).detail());
        return detail == null ? "" : detail.lines().findFirst().orElse("");
    }

    /**
     * 第二层：成本、效率、健康度。和第一层的表分开印，因为它们回答的是两个问题，
     * 而且第二层永远不让构建失败——红一条没人能立刻判断该不该修，混在一起会连累第一层也被忽略。
     */
    private static void printMetrics(List<CaseOutcome> outcomes) {
        List<CaseOutcome> withMetrics = outcomes.stream()
                .filter(o -> o.metrics() != TurnMetrics.EMPTY)
                .toList();
        if (withMetrics.isEmpty()) {
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("第二层：成本 / 效率 / 健康度（每题多次采样取中位数）\n");
        sb.append("-".repeat(96)).append("\n");
        sb.append(String.format(Locale.ROOT, "%-30s %7s %7s %6s %4s %4s %4s %7s %8s%n",
                "CASE", "in", "out", "cache", "轮", "工具", "空转", "耗时", "成本"));
        for (CaseOutcome o : withMetrics) {
            TurnMetrics m = o.metrics();
            sb.append(String.format(Locale.ROOT, "%-30s %7s %7s %6s %4d %4d %4s %6.1fs %8s%n",
                    truncate(o.id(), 30),
                    compact(m.inputTokens()), compact(m.outputTokens()),
                    m.cacheHitRate() < 0 ? "-" : String.format(Locale.ROOT, "%.0f%%", m.cacheHitRate() * 100),
                    m.rounds(), m.toolCalls(),
                    m.roundsBeforeFirstWorkingTool() == Trajectory.NO_TOOL_USE
                            ? "-" : String.valueOf(m.roundsBeforeFirstWorkingTool()),
                    m.elapsedMillis() / 1000.0,
                    m.estimatedCost() == null || m.estimatedCost().isBlank() ? "-" : m.estimatedCost()));
        }

        long totalIn = withMetrics.stream().mapToLong(o -> o.metrics().inputTokens()).sum();
        long totalOut = withMetrics.stream().mapToLong(o -> o.metrics().outputTokens()).sum();
        int attempts = outcomes.stream().mapToInt(o -> o.attempts().size()).sum();
        long toolErrors = outcomes.stream().flatMap(o -> o.attempts().stream())
                .mapToLong(a -> a.metrics().toolErrors()).sum();
        long toolCalls = outcomes.stream().flatMap(o -> o.attempts().stream())
                .mapToLong(a -> a.metrics().toolCalls()).sum();
        long nudged = outcomes.stream().flatMap(o -> o.attempts().stream())
                .filter(a -> a.metrics().stagnationNudges() > 0).count();
        long valved = outcomes.stream().flatMap(o -> o.attempts().stream())
                .filter(a -> a.metrics().safetyValveFinalizations() > 0).count();
        double peakPressure = withMetrics.stream()
                .mapToDouble(o -> o.metrics().contextPressure()).filter(v -> v >= 0).max().orElse(-1);

        sb.append("-".repeat(96)).append("\n");
        sb.append(String.format(Locale.ROOT,
                "合计 in %s / out %s   工具报错率 %.1f%% (%d/%d)   停滞提醒 %d/%d 次 run   安全阀收尾 %d/%d 次 run%n",
                compact(totalIn), compact(totalOut),
                toolCalls == 0 ? 0.0 : toolErrors * 100.0 / toolCalls, toolErrors, toolCalls,
                nudged, attempts, valved, attempts));
        if (peakPressure >= 0) {
            sb.append(String.format(Locale.ROOT, "上下文峰值占用 %.0f%%%n", peakPressure * 100));
        }
        boolean anyCost = withMetrics.stream().map(o -> o.metrics().estimatedCost())
                .anyMatch(c -> c != null && !c.isBlank());
        if (!anyCost) {
            sb.append("（当前 provider 没有成本估算，只有 deepseek / glm 会算人民币；token 数不受影响）\n");
        }
        sb.append("=".repeat(96)).append("\n");
        System.out.print(sb);
    }

    private static String compact(long value) {
        if (value >= 1_000_000) {
            return String.format(Locale.ROOT, "%.1fM", value / 1_000_000.0);
        }
        return value >= 10_000 ? String.format(Locale.ROOT, "%.0fk", value / 1000.0) : String.valueOf(value);
    }

    private static String glyph(CaseOutcome.Status status) {
        return switch (status) {
            case PASS -> "PASS";
            case FAIL -> "FAIL";
            case ROTTED -> "ROTTED";
            case CRASHED -> "CRASH";
            case SKIPPED -> "SKIP";
        };
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\n', ' ').trim();
        return flat.length() <= max ? flat : flat.substring(0, Math.max(0, max - 3)) + "...";
    }

    // ---------------------------------------------------------------- JSON

    private static Path writeJson(List<CaseOutcome> outcomes,
                                  Map<CaseOutcome.Status, Integer> tally,
                                  int counted, double passRate,
                                  String provider, String model, int repeats) {
        ObjectNode root = MAPPER.createObjectNode();
        String runId = RUN_ID.format(Instant.now());
        root.put("runId", runId);
        root.put("startedAt", Instant.now().toString());
        root.put("provider", provider);
        root.put("model", model);
        root.put("repeats", repeats);

        ObjectNode summary = root.putObject("summary");
        tally.forEach((status, count) -> summary.put(status.name().toLowerCase(Locale.ROOT), count));
        summary.put("counted", counted);
        summary.put("passRate", Math.round(passRate * 1000) / 1000.0);

        // 每次尝试的完整对话单独落成 markdown：报告里只放得下分数和一句评语，
        // 「为什么判不过」要能翻回原文核对，否则分数不可证伪
        Path transcriptDir = Path.of("target", "eval-reports", currentReport + "-" + runId);
        ArrayNode cases = root.putArray("cases");
        for (CaseOutcome o : outcomes) {
            ObjectNode node = cases.addObject();
            node.put("suite", o.suite());
            node.put("id", o.id());
            node.put("question", o.question());
            node.put("status", o.status().name());
            node.put("passCount", o.passCount());
            node.put("attemptCount", o.attempts().size());
            writeMetrics(node.putObject("metrics"), o.metrics());
            if (o.note() != null) {
                node.put("note", o.note());
            }
            ArrayNode attempts = node.putArray("attempts");
            int attemptNo = 0;
            for (CaseOutcome.Attempt a : o.attempts()) {
                attemptNo++;
                ObjectNode an = attempts.addObject();
                if (a.answer() != null) {
                    an.put("answer", clipText(a.answer(), ANSWER_IN_JSON_CHARS));
                }
                String transcriptFile = writeTranscript(transcriptDir, o, a, attemptNo);
                if (transcriptFile != null) {
                    an.put("transcriptFile", transcriptFile);
                }
                an.put("passed", a.passed());
                an.put("detail", a.detail());
                an.put("millis", a.millis());
                an.put("toolCalls", a.toolCalls());
                an.put("rounds", a.rounds());
                an.put("toolErrors", a.toolErrors());
                an.put("stagnationNudges", a.stagnationNudges());
                an.put("toolPath", a.toolPath());
                writeMetrics(an.putObject("metrics"), a.metrics());
                if (a.error() != null) {
                    an.put("error", a.error());
                }
            }
        }

        try {
            Path dir = Path.of("target", "eval-reports");
            Files.createDirectories(dir);
            Path file = dir.resolve(currentReport + "-" + runId + ".json");
            String json = MAPPER.writeValueAsString(root);
            Files.writeString(file, json, StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("latest-" + currentReport + ".json"), json,
                    StandardCharsets.UTF_8);
            System.out.println("报告已写入 " + file.toAbsolutePath());
            return file;
        } catch (IOException e) {
            System.err.println("写评测报告失败：" + e);
            return null;
        }
    }

    /** JSON 里每次尝试的回答只留这么长，完整版在对话文件里。 */
    private static final int ANSWER_IN_JSON_CHARS = 4_000;

    /**
     * 把一次尝试写成 markdown：题目、判定、最终回答、整段对话。
     * 写失败只打印不抛——对话文件是给人复核用的，丢了不该让整份报告也丢。
     *
     * @return 相对 {@code target/eval-reports} 的路径；没有可写的内容或写失败时返回 null
     */
    private static String writeTranscript(Path dir, CaseOutcome o, CaseOutcome.Attempt a, int attemptNo) {
        if (a.answer() == null && a.transcript() == null) {
            return null;
        }
        String safeId = o.id().replaceAll("[^A-Za-z0-9._-]", "_");
        Path file = dir.resolve(o.suite() + "-" + safeId + "-" + attemptNo + ".md");
        StringBuilder md = new StringBuilder();
        md.append("# ").append(o.suite()).append(" / ").append(o.id()).append(" · 第 ").append(attemptNo).append(" 次\n\n");
        md.append("- 题目：").append(o.question()).append('\n');
        md.append("- 判定：").append(a.passed() ? "通过" : "未通过").append(" —— ").append(a.detail()).append('\n');
        if (a.error() != null) {
            md.append("- 异常：").append(a.error()).append('\n');
        }
        md.append("- 工具路径：").append(a.toolPath()).append("\n\n");
        md.append("## 最终回答\n\n").append(a.answer() == null || a.answer().isBlank() ? "（空）" : a.answer()).append("\n\n");
        md.append("## 完整对话\n\n").append(a.transcript() == null ? "（未记录）" : a.transcript());
        try {
            Files.createDirectories(dir);
            Files.writeString(file, md.toString(), StandardCharsets.UTF_8);
            return dir.getFileName().resolve(file.getFileName()).toString();
        } catch (IOException e) {
            System.err.println("写对话文件失败：" + file + " —— " + e);
            return null;
        }
    }

    private static String clipText(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit) + "…（共 " + text.length() + " 字符，完整版见对话文件）";
    }

    // ---------------------------------------------------------------- 基线对比

    /**
     * 第二层的告警：相对基线的显著漂移。
     *
     * <p>只报告，不让构建失败。轮数从 8 涨到 20 值得看一眼，但它不一定是 bug——
     * 可能是提示词改了、可能是模型换了。让它红会训练出「忽略红色」的习惯，
     * 那会连累第一层的对错判定一起失去可信度。</p>
     *
     * <p>换了 provider 或模型时直接不比：跨模型比 token 和轮数没有意义。</p>
     */
    private static void printMetricDrift(List<CaseOutcome> outcomes, Baseline baseline) {
        if (baseline.metrics().isEmpty()) {
            System.out.println("（基线里没有第二层指标，跳过漂移检测——它是上一版 harness 写的。）");
            return;
        }
        if (!baseline.provider().isBlank() && !baseline.model().isBlank()
                && !sameModelAsBaseline(baseline)) {
            System.out.printf("（基线是 %s/%s，本次换了模型，跳过指标漂移——跨模型比 token 和轮数没有意义。）%n",
                    baseline.provider(), baseline.model());
            return;
        }
        List<TurnMetrics.Drift> drifts = new ArrayList<>();
        for (CaseOutcome o : outcomes) {
            TurnMetrics before = baseline.metrics().get(o.id());
            if (before != null) {
                drifts.addAll(TurnMetrics.compare(o.id(), before, o.metrics()));
            }
        }
        if (drifts.isEmpty()) {
            System.out.println("指标漂移：无（相对变化和绝对变化都要够大才报）");
            return;
        }
        System.out.println("指标漂移（只报告，不让构建失败）：");
        drifts.stream().filter(TurnMetrics.Drift::worse)
                .forEach(d -> System.out.println("  ↑ 变贵/变慢  " + d.describe()));
        drifts.stream().filter(d -> !d.worse())
                .forEach(d -> System.out.println("  ↓ 变省/变快  " + d.describe()));
    }

    /** 本次跑的 provider/model 存在 flush 的入参里，这里通过最近一次写盘的值判断。 */
    private static boolean sameModelAsBaseline(Baseline baseline) {
        return baseline.provider().equals(currentProvider) && baseline.model().equals(currentModel);
    }

    private static volatile String currentProvider = "";
    private static volatile String currentModel = "";
    private static volatile String currentReport = "eval";

    private static Path baselinePath() {
        String override = System.getProperty("paicli.eval.baseline");
        return override != null && !override.isBlank()
                ? Path.of(override)
                : Path.of("target", "eval-reports", "latest-" + currentReport + ".json");
    }

    /** 读上一次的 id→status。读不到就返回 null，表示「没有基线」而不是「基线全空」。 */
    /** 上一次跑的结论与指标。两层各取所需，只读一次文件。 */
    public record Baseline(Map<String, String> statuses, Map<String, TurnMetrics> metrics,
                           String provider, String model) {
    }

    private static Baseline readBaseline() {
        Path baseline = baselinePath();
        if (!Files.exists(baseline)) {
            return null;
        }
        Map<String, String> statuses = new LinkedHashMap<>();
        Map<String, TurnMetrics> metrics = new LinkedHashMap<>();
        try {
            JsonNode root = MAPPER.readTree(Files.readString(baseline));
            root.path("cases").forEach(n -> {
                String id = n.path("id").asText();
                statuses.put(id, n.path("status").asText());
                if (n.has("metrics")) {
                    metrics.put(id, readMetrics(n.path("metrics")));
                }
            });
            return new Baseline(statuses, metrics,
                    root.path("provider").asText(""), root.path("model").asText(""));
        } catch (IOException e) {
            System.out.println("（基线读不出来，跳过对比：" + e + "）");
            return null;
        }
    }

    private static void writeMetrics(ObjectNode node, TurnMetrics m) {
        node.put("inputTokens", m.inputTokens());
        node.put("outputTokens", m.outputTokens());
        node.put("cachedInputTokens", m.cachedInputTokens());
        node.put("elapsedMillis", m.elapsedMillis());
        node.put("contextPeakTokens", m.contextPeakTokens());
        node.put("contextWindow", m.contextWindow());
        node.put("rounds", m.rounds());
        node.put("toolCalls", m.toolCalls());
        node.put("toolErrors", m.toolErrors());
        node.put("stagnationNudges", m.stagnationNudges());
        node.put("safetyValveFinalizations", m.safetyValveFinalizations());
        node.put("roundsBeforeFirstWorkingTool", m.roundsBeforeFirstWorkingTool());
        if (m.estimatedCost() != null) {
            node.put("estimatedCost", m.estimatedCost());
        }
    }

    private static TurnMetrics readMetrics(JsonNode n) {
        return new TurnMetrics(
                n.path("inputTokens").asLong(), n.path("outputTokens").asLong(),
                n.path("cachedInputTokens").asLong(),
                n.path("estimatedCost").asText(null), n.path("elapsedMillis").asLong(),
                n.path("contextPeakTokens").asLong(), n.path("contextWindow").asLong(),
                n.path("rounds").asInt(), n.path("toolCalls").asInt(),
                n.path("toolErrors").asInt(), n.path("stagnationNudges").asInt(),
                n.path("safetyValveFinalizations").asInt(),
                n.path("roundsBeforeFirstWorkingTool").asInt(Trajectory.NO_TOOL_USE));
    }

    /**
     * 相对基线的变化。{@code regressed} 是这套评测唯一真正重要的输出——
     * 单次跑出来的百分比说明不了任何事，「上次过这次不过的是哪几条」才是信号。
     */
    public record Diff(List<String> regressed, List<String> fixed, List<String> added) {
        public boolean clean() {
            return regressed.isEmpty();
        }
    }

    /** 纯函数，好让退化检测本身能被免费地测到，而不是只在花钱跑评测时才第一次执行。 */
    public static Diff diff(List<CaseOutcome> outcomes, Map<String, String> before) {
        List<String> regressed = new ArrayList<>();
        List<String> fixed = new ArrayList<>();
        List<String> added = new ArrayList<>();
        for (CaseOutcome o : outcomes) {
            String prev = before == null ? null : before.get(o.id());
            if (prev == null) {
                added.add(o.id());
            } else if ("PASS".equals(prev) && o.status() == CaseOutcome.Status.FAIL) {
                regressed.add(o.id());
            } else if ("FAIL".equals(prev) && o.status() == CaseOutcome.Status.PASS) {
                fixed.add(o.id());
            }
        }
        return new Diff(List.copyOf(regressed), List.copyOf(fixed), List.copyOf(added));
    }

    private static void compareWithBaseline(List<CaseOutcome> outcomes, Baseline baseline) {
        if (baseline == null) {
            System.out.println("（无基线可比。本次结果已存为 latest-" + currentReport
                    + ".json，下次跑会自动对比。）");
            return;
        }
        printMetricDrift(outcomes, baseline);
        Diff d = diff(outcomes, baseline.statuses());
        System.out.println("对比基线 " + baselinePath());
        System.out.println("  退化 " + (d.regressed().isEmpty() ? "无" : String.join(", ", d.regressed())));
        System.out.println("  修复 " + (d.fixed().isEmpty() ? "无" : String.join(", ", d.fixed())));
        if (!d.added().isEmpty()) {
            System.out.println("  新增 " + String.join(", ", d.added()));
        }
        if (!d.regressed().isEmpty()) {
            System.out.println("  ↑ 这几条上次是过的，现在不过了——这才是要查的东西。");
        }
    }
}

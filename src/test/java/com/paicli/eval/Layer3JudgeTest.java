package com.paicli.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.eval.harness.CaseOutcome;
import com.paicli.eval.harness.EvalHarness;
import com.paicli.eval.harness.EvalReport;
import com.paicli.eval.harness.Fixtures;
import com.paicli.eval.harness.JudgeHarness;
import com.paicli.eval.harness.Trajectory;
import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 第三层评测：没有唯一答案的题，交给另一个模型按评分规则判。
 *
 * <p>前两层的判据都是确定性的。但「解释得清不清楚」「有没有漏掉关键环节」
 * 「是不是在一本正经地编」写不成断言，而这恰恰是 agent 最容易悄悄变差的地方——
 * 答案文本读起来永远一样自信。</p>
 *
 * <p><b>校准先跑，而且校准不过就不跑正题。</b>裁判也是个模型，它自己就可能判错。
 * 一个没校准的裁判会吐出一串看起来很专业的分数，比没有裁判更糟：
 * 没有裁判时你知道自己不知道，有个坏裁判时你以为自己知道。
 * 校准集用的是<b>客观可判</b>的样本——编造了不存在机制的答案必须判不过、
 * 事实全对的答案必须判过、简短但正确的答案不能因为短而挂——
 * 这些不需要人工标注，判定本身就站得住。</p>
 *
 * <p><b>用法</b>：</p>
 * <pre>{@code
 * mvn test -Dtest=Layer3JudgeTest -DskipTests=false -Dpaicli.eval=true
 * mvn test -Dtest=Layer3JudgeTest#judgeCalibration -DskipTests=false -Dpaicli.eval=true
 * mvn test -Dtest=Layer3JudgeTest -DskipTests=false -Dpaicli.eval=true \
 *          -Dpaicli.eval.judge.provider=anthropic -Dpaicli.eval.judge.model=claude-opus-5
 * }</pre>
 */
@EnabledIfSystemProperty(named = "paicli.eval", matches = "true",
        disabledReason = "第三层评测要调真实模型，需显式 -Dpaicli.eval=true 开启")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("第三层评测：LLM-as-a-Judge")
class Layer3JudgeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 校准通过率下限。20 条里最多错 3 条（17/20 = 85%），错 4 条说明裁判或评分规则有问题。 */
    private static final double MIN_CALIBRATION = Double.parseDouble(
            System.getProperty("paicli.eval.min.calibration", "0.85"));

    /** 开放题的及格率下限。 */
    private static final double MIN_JUDGE = Double.parseDouble(
            System.getProperty("paicli.eval.min.judge", "0.70"));

    /** 开放题默认只跑一次：一次开放题要烧一次 agent run 加一次裁判调用，翻倍很贵。 */
    private static final int REPEATS = Integer.getInteger("paicli.eval.judge.repeats", 1);

    private static LlmClient subject;
    private static JudgeHarness judge;
    private static Path repoRoot;
    private static boolean calibrated;

    @BeforeAll
    static void setUp() {
        repoRoot = Path.of("").toAbsolutePath().normalize();
        subject = EvalHarness.createClient();
        judge = subject == null ? null : JudgeHarness.create(subject);
        EvalReport.reset();
    }

    /**
     * 只跑指定的开放题：{@code -Dpaicli.eval.cases=id1,id2}。排查单题时省钱省时间；不设就全跑。
     * 只跑一部分时不做及格线断言，报告也存成 {@code layer3-partial}，免得把完整基线覆盖掉。
     */
    private static final java.util.Set<String> ONLY_CASES = java.util.Arrays.stream(
                    System.getProperty("paicli.eval.cases", "").split(","))
            .map(String::trim).filter(s -> !s.isEmpty())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    @AfterAll
    static void report() {
        if (judge != null && !EvalReport.isEmpty()) {
            EvalReport.flush(subject.getProviderName(),
                    subject.getModelName() + " / judge=" + judge.modelName(), REPEATS,
                    ONLY_CASES.isEmpty() ? "layer3" : "layer3-partial");
        }
    }

    // =========================================================== 校准

    @Test
    @Order(1)
    @DisplayName("校准：裁判在客观可判的样本上判得对吗")
    void judgeCalibration() {
        assumeTrue(subject != null, "没有可用的 API Key，跳过评测");
        assumeTrue(judge != null,
                "找不到与被测模型不同的裁判 provider。模型不能给自己打分——"
                        + "配一个：-Dpaicli.eval.judge.provider=anthropic");

        System.out.printf("裁判 = %s / %s   被测 = %s / %s%n",
                judge.providerName(), judge.modelName(),
                subject.getProviderName(), subject.getModelName());

        List<JsonNode> cases = readArray("eval/judge-cases.json");
        List<JsonNode> samples = readArray("eval/judge-calibration.json");
        List<String> disagreements = new ArrayList<>();
        List<String> callFailures = new ArrayList<>();
        int agreed = 0;

        for (JsonNode sample : samples) {
            String id = sample.get("id").asText();
            JsonNode target = findCase(cases, sample.get("caseId").asText());
            Trajectory trajectory = syntheticTrajectory(sample.get("toolsUsed"));
            boolean expected = sample.get("expectedPass").asBoolean();
            try {
                LlmJudge.EvaluationResult result = scoreWithRetry(
                        id, target.get("prompt").asText(), target.get("constraints").asText(),
                        sample.get("answer").asText(), trajectory, rubricsOf(target));
                if (result.passed() == expected) {
                    agreed++;
                } else {
                    disagreements.add(String.format(Locale.ROOT,
                            "%s：期望%s，裁判判%s（%.1f 分）— %s\n      本该判对的理由：%s",
                            id, expected ? "过" : "不过", result.passed() ? "过" : "不过",
                            result.weightedScore(), result.summary(), sample.get("why").asText()));
                }
                System.out.printf("  %-26s 期望%-4s 实判%-4s %5.1f 分  %s%n",
                        id, expected ? "过" : "不过", result.passed() ? "过" : "不过",
                        result.weightedScore(), result.passed() == expected ? "✓" : "✗");
            } catch (IOException | RuntimeException e) {
                callFailures.add(id + "：" + e.getMessage());
                System.out.printf("  %-26s 裁判调用失败%n", id);
            }
        }

        // 「裁判打不通」和「裁判判错了」是两回事。全都打不通时报成
        // 「一致率 0%，去修评分规则」会把人引到完全错的方向——
        // 真正的原因可能只是一个过期的 API Key。
        if (callFailures.size() == samples.size()) {
            System.out.println("!! 裁判一次都没调通，校准无法进行。首条错误：\n   " + callFailures.get(0));
            assumeTrue(false, "裁判模型不可用（" + judge.providerName() + "/" + judge.modelName()
                    + "）：" + callFailures.get(0));
        }
        if (!callFailures.isEmpty()) {
            System.out.println("部分裁判调用失败，按不一致计入：" + callFailures.size() + " 条");
            disagreements.addAll(callFailures);
        }

        double rate = (double) agreed / samples.size();
        calibrated = rate >= MIN_CALIBRATION;
        System.out.printf("校准一致率 %.0f%% (%d/%d)%n", rate * 100, agreed, samples.size());
        assertTrue(calibrated, () -> String.format(Locale.ROOT,
                "裁判校准一致率 %.0f%% 低于下限 %.0f%%。裁判判不准时它给的任何分数都没有意义，"
                        + "先修评分规则或换裁判模型，不要读下面的开放题结果。\n    %s",
                rate * 100, MIN_CALIBRATION * 100, String.join("\n    ", disagreements)));
    }

    // =========================================================== 开放题

    @Test
    @Order(2)
    @DisplayName("开放题：让 agent 真答一遍，裁判按评分规则打分")
    void openEndedSuite() {
        assumeTrue(subject != null, "没有可用的 API Key，跳过评测");
        assumeTrue(judge != null, "没有可用的裁判");
        assumeTrue(calibrated, "裁判没通过校准，开放题的分数读不得");

        List<JsonNode> cases = readArray("eval/judge-cases.json");
        List<CaseOutcome> outcomes = new ArrayList<>();

        for (JsonNode node : cases) {
            String id = node.get("id").asText();
            if (!ONLY_CASES.isEmpty() && !ONLY_CASES.contains(id)) {
                continue;
            }
            String prompt = node.get("prompt").asText();
            String constraints = node.get("constraints").asText();
            List<LlmJudge.Rubric> rubrics = rubricsOf(node);

            List<CaseOutcome.Attempt> attempts = new ArrayList<>();
            for (int i = 0; i < REPEATS; i++) {
                EvalHarness.AgentRun run = EvalHarness.run(subject, repoRoot, prompt);
                attempts.add(judgeOne(id, prompt, constraints, rubrics, run));
            }
            outcomes.add(new CaseOutcome("judge", id, prompt,
                    CaseOutcome.majority(attempts), null, attempts));
        }

        outcomes.forEach(EvalReport::add);

        List<CaseOutcome> counted = outcomes.stream().filter(CaseOutcome::counted).toList();
        assumeTrue(!counted.isEmpty(), "开放题没有有效条目");
        long passed = counted.stream().filter(o -> o.status() == CaseOutcome.Status.PASS).count();
        double rate = (double) passed / counted.size();
        String failures = counted.stream()
                .filter(o -> o.status() == CaseOutcome.Status.FAIL)
                .map(o -> "\n  " + o.id() + " ["
                        + (o.attempts().isEmpty() ? "" : o.attempts().get(0).detail()) + "]")
                .reduce("", String::concat);
        if (!ONLY_CASES.isEmpty()) {
            System.out.printf(Locale.ROOT, "只跑了 %s，不做及格线判断：通过 %d/%d%s%n",
                    ONLY_CASES, passed, counted.size(), failures);
            return;
        }
        assertTrue(rate >= MIN_JUDGE, () -> String.format(Locale.ROOT,
                "开放题及格率 %.1f%% (%d/%d) 低于下限 %.0f%%。未通过：%s",
                rate * 100, passed, counted.size(), MIN_JUDGE * 100, failures));
    }

    private static CaseOutcome.Attempt judgeOne(String id, String prompt, String constraints,
                                                List<LlmJudge.Rubric> rubrics,
                                                EvalHarness.AgentRun run) {
        if (run.crashed()) {
            return CaseOutcome.Attempt.of(false, "run 异常：" + run.error(), run);
        }
        if (run.answer().isBlank()) {
            return CaseOutcome.Attempt.of(false, "答案为空", run);
        }
        try {
            LlmJudge.EvaluationResult result = scoreWithRetry(
                    id, prompt, constraints, run.answer(), run.trajectory(), rubrics);
            return CaseOutcome.Attempt.of(result.passed(), verdictDetail(result, rubrics), run);
        } catch (IOException | RuntimeException e) {
            // 裁判没判出来，不等于被测没答好。2026-10-19 why-no-vector-search 的回答没问题，
            // 是裁判给一个维度打了越界分，原来记成未通过，还在基线对比里报成了退化
            return CaseOutcome.Attempt.judgeFailed("裁判调用失败：" + e, run);
        }
    }

    /**
     * 判定说明。第一行是总分和裁判的一句话结论（终端表格只印这一行），后面每个维度一行：给了几分、权重多少、理由是什么。
     * 2026-10-19 之前只留第一行，各维度的分和理由算完就扔，分数高低事后没法核对。
     * 后面几行写成缩进的列表项，落进对话文件「判定」那一条下面正好是子列表。
     */
    static String verdictDetail(LlmJudge.EvaluationResult result, List<LlmJudge.Rubric> rubrics) {
        StringBuilder sb = new StringBuilder(result.hardFailures().isEmpty()
                ? String.format(Locale.ROOT, "%.1f 分 — %s", result.weightedScore(), result.summary())
                : String.format(Locale.ROOT, "%.1f 分，硬性失败：%s",
                        result.weightedScore(), String.join("；", result.hardFailures())));
        for (LlmJudge.DimensionScore score : result.scores()) {
            sb.append("\n  - ").append(score.name()).append(' ').append(score.score()).append("/5");
            rubrics.stream().filter(r -> r.name().equals(score.name())).findFirst().ifPresent(r ->
                    sb.append("（权重 ").append(r.weight()).append(r.hardGate() ? "，硬性" : "").append('）'));
            sb.append("：").append(score.evidence().replaceAll("\\s+", " ").trim());
        }
        return sb.toString();
    }

    /** 裁判偶尔交回不合格的输出（分数越界、JSON 坏了），那是裁判自己的采样噪声，重试一次再认。 */
    private static LlmJudge.EvaluationResult scoreWithRetry(String id, String prompt, String constraints,
                                                            String answer, Trajectory trajectory,
                                                            List<LlmJudge.Rubric> rubrics) throws IOException {
        try {
            return judge.score(id, prompt, constraints, answer, trajectory, rubrics);
        } catch (IOException | RuntimeException first) {
            return judge.score(id, prompt, constraints, answer, trajectory, rubrics);
        }
    }

    // =========================================================== 公共

    /**
     * 校准用的合成轨迹。只需要工具名——轨迹摘要本来就只把结构交给裁判，
     * 工具返回内容一个字都不出本进程。
     */
    private static Trajectory syntheticTrajectory(JsonNode toolsUsed) {
        List<Trajectory.Call> calls = new ArrayList<>();
        if (toolsUsed != null) {
            toolsUsed.forEach(n -> calls.add(new Trajectory.Call(n.asText(), "{}", false)));
        }
        return new Trajectory(List.copyOf(calls), calls.size() + 1, 0, 0, 0,
                calls.isEmpty() ? Trajectory.NO_TOOL_USE : 0);
    }

    private static List<LlmJudge.Rubric> rubricsOf(JsonNode caseNode) {
        List<LlmJudge.Rubric> rubrics = new ArrayList<>();
        caseNode.get("rubrics").forEach(r -> rubrics.add(new LlmJudge.Rubric(
                r.get("name").asText(), r.get("criteria").asText(),
                r.get("weight").asInt(), r.get("hardGate").asBoolean())));
        return rubrics;
    }

    private static JsonNode findCase(List<JsonNode> cases, String id) {
        return cases.stream().filter(c -> c.get("id").asText().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("校准样本引用了不存在的题目：" + id));
    }

    private static List<JsonNode> readArray(String resource) {
        try {
            JsonNode root = MAPPER.readTree(Fixtures.readResource(resource));
            List<JsonNode> nodes = new ArrayList<>();
            root.forEach(nodes::add);
            assertTrue(!nodes.isEmpty(), resource + " 是空的");
            return nodes;
        } catch (IOException e) {
            throw new AssertionError("读不出评测数据集 " + resource, e);
        }
    }
}

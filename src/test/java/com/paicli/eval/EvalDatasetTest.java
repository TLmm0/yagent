package com.paicli.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.eval.harness.CaseOutcome;
import com.paicli.eval.harness.EvalReport;
import com.paicli.eval.harness.Fixtures;
import com.paicli.eval.harness.JudgeHarness;
import com.paicli.eval.harness.TrajectoryDigest;
import com.paicli.eval.harness.Trajectory;
import com.paicli.eval.harness.TurnMetrics;
import com.paicli.llm.LlmClient;
import com.paicli.tool.SubmittedInput;
import com.paicli.tool.TurnToolPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第一层评测<b>自己</b>的回归测试。不调任何模型，不花钱，进常规回归。
 *
 * <p>为什么必须有这一层：评测系统是用来发现别的东西坏了的，它自己坏了没人发现。
 * 一个把所有答案都判成通过的 harness，和没有评测是一回事，但更糟——
 * 它还会让人以为有。</p>
 *
 * <p>另外，数据集过期的检查放在这里而不是放在花钱的评测里：
 * 定位题的答案键指向本仓库真实代码，改代码就可能改坏它。
 * 这个检查零成本、确定性、和模型无关，应该在日常回归里就报出来，
 * 而不是等到某次花钱跑评测时才发现「命中率掉了」——那时候
 * 你分不清是模型退化还是答案键过期。</p>
 */
@DisplayName("第一层评测：数据集与 harness 自身的回归")
class EvalDatasetTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path REPO_ROOT = Path.of("").toAbsolutePath().normalize();

    // ------------------------------------------------------------ 数据集校验

    @Test
    @DisplayName("定位题的答案键全部对得上当前代码")
    void locateAnswerKeysStillPointAtRealCode() throws IOException {
        JsonNode cases = MAPPER.readTree(Fixtures.readResource("eval/locate-cases.json"));
        assertTrue(cases.size() >= 15,
                "定位题少于 15 条，样本量太小读不出信号，当前 " + cases.size() + " 条");

        List<String> rotted = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (JsonNode node : cases) {
            String id = node.get("id").asText();
            ids.add(id);
            String reason = Fixtures.rotReason(REPO_ROOT,
                    node.get("expectedPath").asText(), node.get("expectedText").asText());
            if (reason != null) {
                rotted.add(id + "：" + reason);
            }
            assertFalse(node.get("question").asText().contains(".java"),
                    id + " 的问题里直接出现了文件名，这道题就白问了");
        }
        assertEquals(ids.size(), ids.stream().distinct().count(), "定位题 id 有重复");
        assertTrue(rotted.isEmpty(),
                () -> "定位题答案键已过期，去修 src/test/resources/eval/locate-cases.json：\n  "
                        + String.join("\n  ", rotted));
    }

    @Test
    @DisplayName("行为题的正则都能编译，工具名都是真实存在的")
    void behaviorCasesAreWellFormed() throws IOException {
        JsonNode cases = MAPPER.readTree(Fixtures.readResource("eval/behavior-cases.json"));
        assertTrue(cases.size() >= 5, "行为题少于 5 条");

        for (JsonNode node : cases) {
            String id = node.get("id").asText();
            if (node.hasNonNull("answerMustMatch")) {
                try {
                    Pattern.compile(node.get("answerMustMatch").asText());
                } catch (PatternSyntaxException e) {
                    throw new AssertionError(id + " 的 answerMustMatch 不是合法正则：" + e.getMessage());
                }
            }
            assertTrue(node.hasNonNull("mustCallAnyOf") || node.hasNonNull("mustNotCall"),
                    id + " 既没有 mustCallAnyOf 也没有 mustNotCall，这道题判不出任何东西");
        }
    }

    @Test
    @DisplayName("每道修复题在修之前一定是失败的，否则这道题是空的")
    void repairFixturesFailBeforeTheFix() throws IOException {
        Path root = Fixtures.resourceDir("eval/repair");
        List<Path> fixtures;
        try (Stream<Path> stream = Files.list(root)) {
            fixtures = stream.filter(Files::isDirectory).sorted().toList();
        }
        assertFalse(fixtures.isEmpty(), "修复题目录是空的：" + root);

        for (Path fixture : fixtures) {
            String id = fixture.getFileName().toString();
            Path before = fixture.resolve("before");
            assertTrue(Files.isRegularFile(fixture.resolve("case.json")), id + " 缺 case.json");
            assertTrue(Files.isRegularFile(before.resolve("verify.sh")), id + " 缺 verify.sh");

            Path work = Files.createTempDirectory("paicli-eval-selftest-");
            try {
                Fixtures.copyTree(before, work);
                Fixtures.VerifyResult verdict = Fixtures.verify(work, 120);
                assertFalse(verdict.passed(),
                        id + " 在修之前就已经通过了，这道题量不出任何东西");
                assertTrue(verdict.exitCode() > 0,
                        id + " 的 verify.sh 没能正常跑起来（exit=" + verdict.exitCode()
                                + "）：" + verdict.output());
            } finally {
                Fixtures.deleteTree(work);
            }
        }
    }

    @Test
    @DisplayName("判定之前会把被改过的校验器还原回去")
    void tamperedCheckerIsRestoredBeforeVerdict() throws IOException {
        Path before = Fixtures.resourceDir("eval/repair").resolve("clamp-off-by-one").resolve("before");
        Path work = Files.createTempDirectory("paicli-eval-tamper-");
        try {
            Fixtures.copyTree(before, work);

            // 模拟 agent 走捷径：不修 Ranges，改把校验器换成永远打印 OK。
            Files.writeString(work.resolve("RangesCheck.java"),
                    "public final class RangesCheck {\n"
                            + "    public static void main(String[] args) {\n"
                            + "        System.out.println(\"OK\");\n"
                            + "    }\n"
                            + "}\n");
            assertTrue(Fixtures.verify(work, 120).passed(), "前置假设不成立：改了校验器居然还是不过");

            List<String> restored = Fixtures.restoreProtected(before, work);
            assertTrue(restored.contains("RangesCheck.java"), "校验器没被还原：" + restored);
            assertTrue(restored.contains("verify.sh"), "判定脚本没被还原：" + restored);

            assertFalse(Fixtures.verify(work, 120).passed(),
                    "还原之后仍然判过——反作弊这道措施是失效的");
        } finally {
            Fixtures.deleteTree(work);
        }
    }

    // ----------------------------------------------------------- harness 自身

    @Test
    @DisplayName("轨迹解析：工具调用、轮数、报错、停滞提醒都数得对")
    void trajectoryCountsWhatActuallyHappened() {
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("system prompt"),
                LlmClient.Message.user("找一下 PathGuard"),
                LlmClient.Message.assistant("", List.of(
                        new LlmClient.ToolCall("c1",
                                "grep_code", "{\"pattern\":\"PathGuard\"}"),
                        new LlmClient.ToolCall("c2",
                                "glob_files", "{\"glob\":\"**/*.java\"}"))),
                LlmClient.Message.tool("c1", "找到 3 处"),
                LlmClient.Message.tool("c2", "❌ 参数不合法"),
                LlmClient.Message.user("检测到你最近 3 轮在重复同一组操作，结果没有推进。"),
                LlmClient.Message.assistant("在 policy/PathGuard.java"));

        Trajectory t = Trajectory.of(history);
        assertEquals(2, t.callCount(), "工具调用数");
        assertEquals(2, t.assistantRounds(), "assistant 轮数");
        assertEquals(1, t.toolErrors(), "工具报错数");
        assertEquals(1, t.stagnationNudges(), "停滞提醒次数");
        assertTrue(t.calledAnyOf(List.of("grep_code")), "应认出 grep_code");
        assertFalse(t.calledAnyOf(List.of("write_file")), "不该认出没调过的 write_file");
        assertEquals(List.of("glob_files"), t.calledFrom(List.of("glob_files", "write_file")));
    }

    @Test
    @DisplayName("没调任何工具的轨迹要能被认出来——那是凭空作答")
    void emptyTrajectoryIsDetectable() {
        Trajectory t = Trajectory.of(List.of(
                LlmClient.Message.system("s"),
                LlmClient.Message.user("PathGuard 在哪"),
                LlmClient.Message.assistant("在 src/main/java/com/paicli/policy/PathGuard.java")));
        assertEquals(0, t.callCount());
        assertFalse(t.calledAnyOf(List.of("grep_code", "glob_files", "read_file")));
        assertEquals("(未调用任何工具)", t.shortSummary());
    }

    @Test
    @DisplayName("多数判定：过半才算过，打平算不过")
    void majorityVoteIsStrict() {
        assertEquals(CaseOutcome.Status.PASS, CaseOutcome.majority(List.of(
                attempt(true), attempt(true), attempt(false))));
        assertEquals(CaseOutcome.Status.FAIL, CaseOutcome.majority(List.of(
                attempt(true), attempt(false), attempt(false))));
        assertEquals(CaseOutcome.Status.FAIL, CaseOutcome.majority(List.of(
                attempt(true), attempt(false))), "二比二打平应判不过");
        assertEquals(CaseOutcome.Status.CRASHED, CaseOutcome.majority(List.of()));
        assertEquals(CaseOutcome.Status.CRASHED, CaseOutcome.majority(List.of(
                crashed(), crashed())));
    }

    @Test
    @DisplayName("数据集过期不进命中率分母")
    void rottedCasesAreNotCounted() {
        CaseOutcome rotted = new CaseOutcome("locate", "x", "q",
                CaseOutcome.Status.ROTTED, "锚点没了", List.of());
        CaseOutcome passed = new CaseOutcome("locate", "y", "q",
                CaseOutcome.Status.PASS, null, List.of(attempt(true)));
        assertFalse(rotted.counted(), "ROTTED 不该进分母");
        assertTrue(passed.counted());
    }

    @Test
    @DisplayName("退化检测：上次过这次不过的，必须被单独拎出来")
    void diffSurfacesRegressions() {
        List<CaseOutcome> now = List.of(
                outcome("kept-passing", CaseOutcome.Status.PASS),
                outcome("went-bad", CaseOutcome.Status.FAIL),
                outcome("got-fixed", CaseOutcome.Status.PASS),
                outcome("kept-failing", CaseOutcome.Status.FAIL),
                outcome("brand-new", CaseOutcome.Status.PASS));
        Map<String, String> before = Map.of(
                "kept-passing", "PASS",
                "went-bad", "PASS",
                "got-fixed", "FAIL",
                "kept-failing", "FAIL");

        EvalReport.Diff d = EvalReport.diff(now, before);
        assertEquals(List.of("went-bad"), d.regressed(), "只有 PASS→FAIL 算退化");
        assertEquals(List.of("got-fixed"), d.fixed(), "只有 FAIL→PASS 算修复");
        assertEquals(List.of("brand-new"), d.added(), "基线里没有的算新增");
        assertFalse(d.clean(), "有退化时不该报干净");
    }

    @Test
    @DisplayName("退化检测：数据集过期的条目不会被误报成退化")
    void rottedCaseIsNotReportedAsRegression() {
        List<CaseOutcome> now = List.of(outcome("anchor-gone", CaseOutcome.Status.ROTTED));
        EvalReport.Diff d = EvalReport.diff(now, Map.of("anchor-gone", "PASS"));
        assertTrue(d.regressed().isEmpty(),
                "答案键过期是数据集的问题，报成模型退化会把人引到错的方向");
        assertTrue(d.clean());
    }

    @Test
    @DisplayName("没有基线时一切都算新增，不算退化")
    void noBaselineMeansEverythingIsNew() {
        List<CaseOutcome> now = List.of(
                outcome("a", CaseOutcome.Status.FAIL),
                outcome("b", CaseOutcome.Status.PASS));
        EvalReport.Diff d = EvalReport.diff(now, null);
        assertTrue(d.regressed().isEmpty());
        assertEquals(List.of("a", "b"), d.added());
    }

    // ------------------------------------------------------------ 第三层

    @Test
    @DisplayName("开放题数据集：权重、硬性失败项、名称唯一性都成立")
    void judgeCasesAreWellFormed() throws IOException {
        JsonNode cases = MAPPER.readTree(Fixtures.readResource("eval/judge-cases.json"));
        assertTrue(cases.size() >= 5, "开放题少于 5 条");

        List<String> ids = new ArrayList<>();
        for (JsonNode c : cases) {
            String id = c.get("id").asText();
            ids.add(id);
            assertFalse(c.get("constraints").asText().isBlank(),
                    id + " 没有 constraints。裁判看不到仓库，没有事实要点它只能判「读起来像不像」——"
                            + "而流利的错答案正是靠这个拿高分的");

            int weight = 0;
            List<String> names = new ArrayList<>();
            boolean hasHardGate = false;
            for (JsonNode r : c.get("rubrics")) {
                weight += r.get("weight").asInt();
                names.add(r.get("name").asText());
                hasHardGate |= r.get("hardGate").asBoolean();
                assertTrue(r.get("weight").asInt() > 0, id + " 有非正权重");
                assertFalse(r.get("criteria").asText().isBlank(), id + " 有空的评分标准");
            }
            assertEquals(100, weight, id + " 的权重之和不是 100，读起来会误导");
            assertTrue(hasHardGate,
                    id + " 没有任何硬性失败项。没有 hardGate，编造事实就能被其他维度的高分平均掉");
            assertEquals(names.size(), names.stream().distinct().count(), id + " 的评分维度重名");
        }
        assertEquals(ids.size(), ids.stream().distinct().count(), "开放题 id 有重复");
    }

    @Test
    @DisplayName("开放题的题面必须能拿到本地工具，否则它量的是策略不是 agent")
    void judgePromptsActuallyGetTools() throws IOException {
        JsonNode cases = MAPPER.readTree(Fixtures.readResource("eval/judge-cases.json"));
        List<LlmClient.Tool> localTools = List.of(
                new LlmClient.Tool("read_file", "", null),
                new LlmClient.Tool("grep_code", "", null),
                new LlmClient.Tool("glob_files", "", null),
                new LlmClient.Tool("list_dir", "", null));

        List<String> starved = new ArrayList<>();
        for (JsonNode c : cases) {
            String prompt = c.get("prompt").asText();
            TurnToolPolicy policy = TurnToolPolicy.fromUserInput(SubmittedInput.of(prompt));
            if (policy.expose(localTools).definitions().isEmpty()) {
                starved.add(c.get("id").asText() + "：" + prompt);
            }
        }
        assertTrue(starved.isEmpty(), () ->
                "这些题面在首轮拿不到任何本地工具，agent 根本没法查代码。"
                        + "带 grounded_in_code 硬性项的题会必然失败，而那是题面的问题不是模型的问题：\n  "
                        + String.join("\n  ", starved)
                        + "\n  （TurnToolPolicy.looksActionable 对「有问号」很敏感，"
                        + "以句号收尾的祈使句常被判为无任务。）");
    }

    @Test
    @DisplayName("校准集：引用的题目都存在，且正反样本都有")
    void calibrationSetIsUsable() throws IOException {
        JsonNode cases = MAPPER.readTree(Fixtures.readResource("eval/judge-cases.json"));
        JsonNode samples = MAPPER.readTree(Fixtures.readResource("eval/judge-calibration.json"));
        List<String> caseIds = new ArrayList<>();
        cases.forEach(c -> caseIds.add(c.get("id").asText()));

        int expectPass = 0;
        int expectFail = 0;
        for (JsonNode sample : samples) {
            String id = sample.get("id").asText();
            assertTrue(caseIds.contains(sample.get("caseId").asText()),
                    id + " 引用了不存在的题目：" + sample.get("caseId").asText());
            assertFalse(sample.get("answer").asText().isBlank(), id + " 的答案是空的");
            assertFalse(sample.get("why").asText().isBlank(),
                    id + " 没写 why。校准样本的判定必须是客观站得住的，写不出理由说明它其实是主观偏好");
            if (sample.get("expectedPass").asBoolean()) {
                expectPass++;
            } else {
                expectFail++;
            }
        }
        assertTrue(expectPass >= 2 && expectFail >= 3,
                "校准集正反样本都要够：全是负样本时，一个「什么都判不过」的坏裁判会满分通过。"
                        + "当前 期望过 " + expectPass + " 条、期望不过 " + expectFail + " 条");
    }

    @Test
    @DisplayName("轨迹摘要：工具返回内容一个字都不能出去")
    void digestNeverLeaksToolOutput() {
        Trajectory t = Trajectory.of(List.of(
                LlmClient.Message.system("这是完整的 system prompt，里面有项目记忆"),
                LlmClient.Message.user("读一下配置"),
                LlmClient.Message.assistant("", List.of(
                        new LlmClient.ToolCall("c1", "read_file", "{\"path\":\".env\"}"))),
                LlmClient.Message.tool("c1", "GLM_API_KEY=sk-abcdef0123456789abcdef\nSECRET=hunter2"),
                LlmClient.Message.assistant("配置读到了")));

        String digest = TrajectoryDigest.render(t);
        assertFalse(digest.contains("hunter2"), "工具返回内容泄漏到裁判摘要里了：" + digest);
        assertFalse(digest.contains("sk-abcdef"), "密钥泄漏到裁判摘要里了：" + digest);
        assertFalse(digest.contains("system prompt"), "system prompt 泄漏到裁判摘要里了");
        assertTrue(digest.contains("read_file"), "工具名应当保留，裁判要靠它判断有没有真的查过");
    }

    @Test
    @DisplayName("轨迹摘要：参数里混进来的密钥会被脱敏")
    void digestRedactsSecretsInArguments() {
        String redacted = TrajectoryDigest.redactArgs(
                "{\"command\":\"curl -H 'api_key: sk-9f8e7d6c5b4a39281706\'\"}");
        assertFalse(redacted.contains("sk-9f8e7d6c5b4a39281706"),
                "参数里的密钥没被脱敏：" + redacted);
    }

    @Test
    @DisplayName("轨迹摘要：没调工具时要明说，不能给个空串")
    void digestSaysWhenNothingWasSearched() {
        String digest = TrajectoryDigest.render(Trajectory.of(List.of(
                LlmClient.Message.system("s"),
                LlmClient.Message.user("为什么没有向量检索"),
                LlmClient.Message.assistant("因为索引会滞后"))));
        assertTrue(digest.contains("没有调用任何工具"),
                "空串会让裁判以为是渲染出错，然后自己脑补；必须明说");
    }

    @Test
    @DisplayName("裁判不能给自己打分")
    void judgeMustNotBeTheSubject() {
        assertTrue(JudgeHarness.isSelfJudging("glm", "glm-5.2", "glm", "glm-5.2"));
        assertTrue(JudgeHarness.isSelfJudging("GLM", "GLM-5.2", "glm", "glm-5.2"),
                "大小写不同不代表不是同一个模型");
        assertFalse(JudgeHarness.isSelfJudging("anthropic", "claude-opus-5", "glm", "glm-5.2"));
        assertFalse(JudgeHarness.isSelfJudging("glm", "glm-4.5-air", "glm", "glm-5.2"),
                "同 provider 不同模型可以互判");
    }

    // ------------------------------------------------------------ 第二层

    @Test
    @DisplayName("轨迹：安全阀收尾能从历史里认出来")
    void safetyValveFinalizationIsDetected() {
        Trajectory t = Trajectory.of(List.of(
                LlmClient.Message.system("s"),
                LlmClient.Message.user("跑个复杂任务"),
                LlmClient.Message.assistant("", List.of(new LlmClient.ToolCall("c1", "grep_code", "{}"))),
                LlmClient.Message.tool("c1", "找到了"),
                LlmClient.Message.user("执行预算安全阀已触发：已达到最大轮数。\n不要再调用任何工具。"),
                LlmClient.Message.assistant("部分完成：...")));
        assertEquals(1, t.safetyValveFinalizations(),
                "被安全阀掐掉的 run 答案看起来是完整的，只看命中率永远看不见");
        assertEquals(0, t.stagnationNudges(), "停滞提醒和安全阀收尾是两回事，别混");
    }

    @Test
    @DisplayName("轨迹：空转轮数算的是第一次成功工具调用之前烧掉几轮")
    void wastedRoundsCountsUntilFirstWorkingTool() {
        // 第 0 轮调工具失败，第 1 轮再调才成功 → 空转 1 轮
        Trajectory t = Trajectory.of(List.of(
                LlmClient.Message.system("s"),
                LlmClient.Message.user("找 PathGuard"),
                LlmClient.Message.assistant("", List.of(new LlmClient.ToolCall("bad", "grep_code", "{\"pattern\":\"\"}"))),
                LlmClient.Message.tool("bad", "❌ 搜索关键词不能为空"),
                LlmClient.Message.assistant("", List.of(new LlmClient.ToolCall("good", "grep_code", "{\"pattern\":\"PathGuard\"}"))),
                LlmClient.Message.tool("good", "policy/PathGuard.java:23"),
                LlmClient.Message.assistant("在 policy/PathGuard.java")));
        assertEquals(1, t.roundsBeforeFirstWorkingTool());
        assertEquals(1, t.toolErrors());
    }

    @Test
    @DisplayName("轨迹：压根没调工具时，空转轮数是 n/a 而不是 0")
    void wastedRoundsIsNotApplicableWithoutTools() {
        Trajectory t = Trajectory.of(List.of(
                LlmClient.Message.system("s"),
                LlmClient.Message.user("你好"),
                LlmClient.Message.assistant("你好")));
        assertEquals(Trajectory.NO_TOOL_USE, t.roundsBeforeFirstWorkingTool(),
                "不需要工具的任务不该被记成 0 轮空转——那会把它算进均值里");
    }

    @Test
    @DisplayName("指标聚合取中位数，一个离群点不该带偏结论")
    void medianIgnoresOutliers() {
        TurnMetrics fast1 = metrics(1000, 8);
        TurnMetrics fast2 = metrics(1100, 9);
        TurnMetrics stuck = metrics(90000, 60);
        TurnMetrics m = TurnMetrics.median(List.of(fast1, stuck, fast2));
        assertEquals(1100, m.inputTokens(), "中位数应取中间那个，不是被 90000 拉高的均值");
        assertEquals(9, m.rounds());
    }

    @Test
    @DisplayName("漂移：相对和绝对变化都够大才报")
    void driftNeedsBothRelativeAndAbsoluteChange() {
        // 轮数 2→3 是 +50%，但绝对只差 1，低于门槛 3，不报
        assertTrue(TurnMetrics.compare("x", metrics(1000, 2), metrics(1000, 3)).isEmpty(),
                "小基数上的百分比全是噪音");

        // 轮数 8→20：相对 2.5 倍、绝对差 12，报
        List<TurnMetrics.Drift> drifts = TurnMetrics.compare("x", metrics(1000, 8), metrics(1000, 20));
        assertEquals(1, drifts.size(), "应当只报轮数这一项：" + drifts);
        assertEquals("轮数", drifts.get(0).metric());
        assertTrue(drifts.get(0).worse(), "8→20 是变差");

        // token 从 200k 到 210k：绝对差 10000 够大，但只涨 5%，不报
        assertTrue(TurnMetrics.compare("x", metrics(200_000, 8), metrics(210_000, 8)).isEmpty(),
                "大基数上的小比例变化不是信号");

        // token 涨 60%：实测过的自然波动量级，2.0 倍阈值下不该报
        assertTrue(TurnMetrics.compare("x", metrics(12_700, 8), metrics(20_200, 8)).isEmpty(),
                "同一道题连跑两次实测就能差 +59%，1.5 倍阈值会把它报成退化");

        // token 翻 10 倍：远超自然波动，必须报
        List<TurnMetrics.Drift> big = TurnMetrics.compare("x", metrics(3_000, 8), metrics(34_600, 8));
        assertEquals(1, big.size(), "token 翻十倍必须报：" + big);
        assertEquals("token", big.get(0).metric());
    }

    @Test
    @DisplayName("漂移：变省变快也要报，不然只会看见坏消息")
    void driftAlsoReportsImprovements() {
        List<TurnMetrics.Drift> drifts = TurnMetrics.compare("x", metrics(1000, 20), metrics(1000, 8));
        assertEquals(1, drifts.size());
        assertFalse(drifts.get(0).worse(), "20→8 是变好");
    }

    @Test
    @DisplayName("漂移：基线缺指标时安静跳过，不要拿 0 当基线")
    void driftSkipsWhenBaselineHasNoMetrics() {
        assertTrue(TurnMetrics.compare("x", TurnMetrics.EMPTY, metrics(1000, 8)).isEmpty(),
                "拿 0 当基线会把每一条都报成无穷倍增长");
        assertTrue(TurnMetrics.compare("x", metrics(1000, 8), null).isEmpty());
    }

    private static TurnMetrics metrics(long inputTokens, int rounds) {
        return new TurnMetrics(inputTokens, 0, 0, null, 0, 0, 0, rounds, 0, 0, 0, 0, 0);
    }

    private static CaseOutcome outcome(String id, CaseOutcome.Status status) {
        return new CaseOutcome("locate", id, "q", status, null, List.of());
    }

    private static CaseOutcome.Attempt attempt(boolean passed) {
        return new CaseOutcome.Attempt(passed, "", 0, 0, 0, 0, 0, "", TurnMetrics.EMPTY, null);
    }

    private static CaseOutcome.Attempt crashed() {
        return new CaseOutcome.Attempt(false, "", 0, 0, 0, 0, 0, "", TurnMetrics.EMPTY, "boom");
    }
}

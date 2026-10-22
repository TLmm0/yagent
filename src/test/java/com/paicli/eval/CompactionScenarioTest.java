package com.paicli.eval;

import com.paicli.eval.harness.CompactionScenario;
import com.paicli.eval.harness.CompactionScenario.Fact;
import com.paicli.eval.harness.CompactionScenario.Stage;
import com.paicli.eval.harness.SummaryFactChecker;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClient.Message;
import com.paicli.memory.ConversationHistoryCompactor;
import com.paicli.memory.ConversationHistoryCompactor.SummaryMode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守 {@link CompactionScenario} 这份评测数据本身，免费、不调模型（同 {@code EvalDatasetTest} 的思路）。
 *
 * <p>压缩对比评测按事实在会话里的位置分前半段、后半段统计，还要求分段摘要时每条事实恰好落在一段里。
 * 改了场景、改了压缩的拼接方式，这些前提就可能不再成立，评测还会照常出数字，
 * 但已经不是在测它声称测的东西了。</p>
 */
class CompactionScenarioTest {

    private static final Path REPO = Path.of("").toAbsolutePath().normalize();

    @Test
    void lateFactsComeAfterAllEarlierOnes() {
        CapturingModel model = new CapturingModel();
        List<Message> history = new ArrayList<>(CompactionScenario.history(REPO));

        new ConversationHistoryCompactor(model, 3, SummaryMode.FULL).compactWhenNeeded(history, 0);

        String sent = model.requests.get(0);
        int lastEarlier = -1;
        int firstLate = Integer.MAX_VALUE;
        for (Fact fact : CompactionScenario.facts()) {
            int at = sent.indexOf(fact.sourceMarker());
            assertTrue(at >= 0, fact.id() + " 应当在会话里");
            if (fact.stage() == Stage.LATE) {
                firstLate = Math.min(firstLate, at);
            } else {
                lastEarlier = Math.max(lastEarlier, at);
            }
        }
        assertTrue(lastEarlier < firstLate, "报告按前半段 / 后半段分开统计，后半段的事实必须都排在前半段之后");
    }

    @Test
    void executeToolCallerInTheScriptMatchesTheRealCode() throws IOException {
        List<String> callers = new ArrayList<>();
        try (Stream<Path> files = Files.walk(REPO.resolve("src/main/java/com/paicli"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String code = line.trim();
                    if (code.contains("executeTool(") && !code.matches("(public|protected|private|/\\*|\\*|//).*")) {
                        callers.add(file.getFileName().toString());
                    }
                }
            }
        }
        assertEquals(List.of(CompactionScenario.EXECUTE_TOOL_CALLER + ".java"), callers,
                "场景里写着「main 代码里直接调 executeTool 的只有这一处」，grep 却是在真实仓库上跑的；"
                        + "对不上时摘要照 grep 结果写，会被裁判判成和参考事实矛盾。改 CompactionScenario.EXECUTE_TOOL_CALLER");
    }

    @Test
    void mapReduceSeesEveryFactExactlyOnce() {
        CapturingModel model = new CapturingModel();
        List<Message> history = new ArrayList<>(CompactionScenario.history(REPO));

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(model, 3, SummaryMode.MAP_REDUCE).compactWhenNeeded(history, 0);

        assertTrue(outcome.summaryParts() >= 2, "场景应当触发分段：" + outcome.summaryParts());
        List<String> mapPrompts = model.prompts.stream().filter(p -> p.contains("切开后的第")).toList();
        assertEquals(outcome.summaryParts(), mapPrompts.size());
        for (Fact fact : CompactionScenario.facts()) {
            long holding = mapPrompts.stream().filter(p -> p.contains(fact.sourceMarker())).count();
            assertEquals(1, holding, fact.id() + " 应当恰好落在一段里");
        }
    }

    @Test
    void fullModeSendsEveryFactInOneRequest() {
        CapturingModel model = new CapturingModel();
        List<Message> history = new ArrayList<>(CompactionScenario.history(REPO));

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(model, 3, SummaryMode.FULL).compactWhenNeeded(history, 0);

        assertTrue(outcome.summarized());
        assertEquals(1, model.requests.size(), "整段发送只调一次");
        String sent = model.requests.get(0);
        for (Fact fact : CompactionScenario.facts()) {
            assertTrue(sent.contains(fact.sourceMarker()), fact.id() + " 应当在整段发送的请求里");
        }
        assertFalse(sent.contains("现在能看到缓存命中率吗"), "最近 3 轮不进摘要请求");
    }

    @Test
    void recentRoundsStayOutOfEverySummaryInput() {
        CapturingModel model = new CapturingModel();
        List<Message> history = new ArrayList<>(CompactionScenario.history(REPO));

        new ConversationHistoryCompactor(model, 3, SummaryMode.MAP_REDUCE).compactWhenNeeded(history, 0);

        for (String prompt : model.prompts) {
            assertFalse(prompt.contains("现在能看到缓存命中率吗"), "最近 3 轮原样保留，不进摘要");
            assertFalse(prompt.contains("继续把剩下的弄完"));
        }
        assertEquals("继续把剩下的弄完。", history.get(history.size() - 1).content());
        String recent = CompactionScenario.recentRoundsText(CompactionScenario.history(REPO));
        assertTrue(recent.startsWith("用户：现在能看到缓存命中率吗？"), recent);
    }

    @Test
    void factCheckerReadsJudgeOutputAndNeverGuesses() throws IOException {
        List<Fact> facts = CompactionScenario.facts();
        String judged = """
                ```json
                {"results":[
                  {"id":"F01","verdict":"retained","evidence":"只放内存"},
                  {"id":"F03","verdict":"contradicted","evidence":"TTL 10 分钟"},
                  {"id":"F09","verdict":"maybe"}
                ]}
                ```""";

        List<SummaryFactChecker.Check> checks = SummaryFactChecker.parse(judged, facts);

        assertEquals(facts.size(), checks.size(), "每条事实都有一个结论");
        assertEquals(SummaryFactChecker.Verdict.RETAINED, verdictOf(checks, "F01"));
        assertEquals(SummaryFactChecker.Verdict.CONTRADICTED, verdictOf(checks, "F03"));
        assertEquals(SummaryFactChecker.Verdict.ERROR, verdictOf(checks, "F09"), "看不懂的结论记 ERROR");
        assertEquals(SummaryFactChecker.Verdict.ERROR, verdictOf(checks, "F14"), "裁判漏判的不能当成缺失");
    }

    private static SummaryFactChecker.Verdict verdictOf(List<SummaryFactChecker.Check> checks, String id) {
        return checks.stream().filter(c -> c.factId().equals(id)).findFirst().orElseThrow().verdict();
    }

    /** 假的摘要模型：记下每次收到的提示词，统一回「摘要」。会被并发调用。 */
    private static final class CapturingModel implements LlmClient {
        /** 每次请求的最后一条消息（拼文字的两种方式里，原文就在这一条）。 */
        private final List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        /** 每次请求的全部消息连起来（整段发送时原文分散在各条消息里）。 */
        private final List<String> requests = Collections.synchronizedList(new ArrayList<>());

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            prompts.add(messages.get(messages.size() - 1).content());
            StringBuilder all = new StringBuilder();
            for (Message m : messages) {
                all.append(m.content()).append('\n');
            }
            requests.add(all.toString());
            return new ChatResponse("assistant", "摘要", null, 0, 0);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() {
            return "capture";
        }

        @Override
        public String getProviderName() {
            return "capture";
        }
    }
}

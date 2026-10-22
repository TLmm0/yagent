package com.paicli.eval;

import com.paicli.eval.harness.AuditRotationScenario;
import com.paicli.eval.harness.CompactionScenario.Fact;
import com.paicli.eval.harness.CompactionScenario.Stage;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClient.Message;
import com.paicli.memory.ConversationHistoryCompactor;
import com.paicli.memory.ConversationHistoryCompactor.SummaryMode;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守 {@link AuditRotationScenario} 这份评测数据，免费、不调模型（同 {@link CompactionScenarioTest}）。
 *
 * <p>评测报告按前后半段统计；每条事实的原话在会话里只能出现一次，否则摘要从另一处抄到也算「保留」，
 * 测不出它到底记没记住那一处。原话也不能落在会被截短的长工具结果里，分段拼原文时要原样看得到。</p>
 */
class AuditRotationScenarioTest {

    private static final Path REPO = Path.of("").toAbsolutePath().normalize();

    @Test
    void fiftyFactsSplitEvenlyIntoTwoHalves() {
        List<Fact> facts = AuditRotationScenario.facts();

        assertEquals(50, facts.size());
        assertEquals(50, facts.stream().map(Fact::id).distinct().count(), "事实编号不能重复");
        assertEquals(25, facts.stream().filter(f -> f.stage() == Stage.LATE).count(), "前后半段各 25 条");
    }

    @Test
    void everyMarkerAppearsExactlyOnceInWhatMapReduceSees() {
        CapturingModel model = new CapturingModel();

        ConversationHistoryCompactor.Outcome outcome = new ConversationHistoryCompactor(model, 3, SummaryMode.MAP_REDUCE)
                .compactWhenNeeded(new ArrayList<>(AuditRotationScenario.history(REPO)), 0);

        assertTrue(outcome.summaryParts() >= 2, "场景应当长到要分段：" + outcome.summaryParts());
        String seen = String.join("\n", model.mapPrompts());
        for (Fact fact : AuditRotationScenario.facts()) {
            int first = seen.indexOf(fact.sourceMarker());
            assertTrue(first >= 0, fact.id() + " 的原话应当原样出现在分段原文里：" + fact.sourceMarker());
            assertEquals(first, seen.lastIndexOf(fact.sourceMarker()), fact.id() + " 的原话只能出现一次：" + fact.sourceMarker());
        }
    }

    @Test
    void lateFactsComeAfterAllEarlierOnesAndFullModeSeesEveryFact() {
        CapturingModel model = new CapturingModel();

        new ConversationHistoryCompactor(model, 3, SummaryMode.FULL)
                .compactWhenNeeded(new ArrayList<>(AuditRotationScenario.history(REPO)), 0);

        String sent = model.requests.get(0);
        int lastEarlier = -1;
        int firstLate = Integer.MAX_VALUE;
        for (Fact fact : AuditRotationScenario.facts()) {
            int at = sent.indexOf(fact.sourceMarker());
            assertTrue(at >= 0, fact.id() + " 应当在整段发送的请求里");
            if (fact.stage() == Stage.LATE) {
                firstLate = Math.min(firstLate, at);
            } else {
                lastEarlier = Math.max(lastEarlier, at);
            }
        }
        assertTrue(lastEarlier < firstLate, "报告按前半段 / 后半段分开统计，后半段的事实必须都排在前半段之后");
    }

    @Test
    void recentRoundsStayOutOfEverySummaryInput() {
        CapturingModel model = new CapturingModel();
        List<Message> history = new ArrayList<>(AuditRotationScenario.history(REPO));

        new ConversationHistoryCompactor(model, 3, SummaryMode.MAP_REDUCE).compactWhenNeeded(history, 0);

        for (String prompt : model.prompts) {
            assertFalse(prompt.contains("现在审计目录里有几个文件"), "最近 3 轮原样保留，不进摘要");
            assertFalse(prompt.contains("清理命令先只支持删过期文件"));
        }
        assertEquals("继续。", history.get(history.size() - 1).content());
    }

    /** 假的摘要模型：记下每次收到的提示词，统一回「摘要」。会被并发调用。 */
    private static final class CapturingModel implements LlmClient {
        private final List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        private final List<String> requests = Collections.synchronizedList(new ArrayList<>());

        List<String> mapPrompts() {
            synchronized (prompts) {
                return prompts.stream().filter(p -> p.contains("切开后的第")).toList();
            }
        }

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

package com.paicli.memory;

import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ConversationHistoryCompactorTest {

    /**
     * 未达阈值时不压缩。
     */
    @Test
    void doesNothingWhenBelowTrigger() {
        StubCompactor c = new StubCompactor("MOCK SUMMARY", 3);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("system"));
        history.add(LlmClient.Message.user("hi"));

        boolean compacted = c.compactIfNeeded(history, 100_000);

        assertFalse(compacted);
        assertEquals(2, history.size());
        assertEquals(0, c.summarizeCalls.get());
    }

    /**
     * 手动压缩忽略阈值，但仍保留最近若干轮。
     */
    @Test
    void compactNowIgnoresTriggerAndKeepsRecentTurns() {
        StubCompactor c = new StubCompactor("MANUAL SUMMARY", 2);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("SYSTEM_PROMPT"));
        for (int i = 0; i < 3; i++) {
            history.add(LlmClient.Message.user("Q" + i));
            history.add(LlmClient.Message.assistant("A" + i));
        }

        boolean compacted = c.compactNow(history);

        assertTrue(compacted);
        assertEquals(1, c.summarizeCalls.get());
        assertTrue(history.get(1).content().contains("MANUAL SUMMARY"));
        assertEquals(5, history.size());
        assertTrue(history.get(3).content().startsWith("Q2"));
    }

    /**
     * 用户轮次太少时不压缩。
     * 没几轮可压，压了只会丢信息。
     */
    @Test
    void doesNothingWhenUserTurnsTooFew() {
        // 只有 2 个 user message，retainRecent=3，不应该压缩（即使 token 超阈值）
        StubCompactor c = new StubCompactor("MOCK SUMMARY", 3);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("system"));
        history.add(LlmClient.Message.user(longText(20_000)));
        history.add(LlmClient.Message.assistant(longText(20_000)));
        history.add(LlmClient.Message.user(longText(20_000)));
        history.add(LlmClient.Message.assistant(longText(20_000)));

        boolean compacted = c.compactIfNeeded(history, 100);

        assertFalse(compacted, "user turns 不够 retainRecent 时应跳过");
        assertEquals(5, history.size());
        assertEquals(0, c.summarizeCalls.get());
    }

    /**
     * 压缩早期轮次并保留最近轮次原文。
     */
    @Test
    void compactsOldRoundsAndKeepsRecentTurns() {
        StubCompactor c = new StubCompactor("MOCK SUMMARY OF OLD CONTENT", 2);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("SYSTEM_PROMPT"));
        // 6 轮 user/assistant
        for (int i = 0; i < 6; i++) {
            history.add(LlmClient.Message.user("Q" + i + ": " + longText(5_000)));
            history.add(LlmClient.Message.assistant("A" + i + ": " + longText(5_000)));
        }

        boolean compacted = c.compactIfNeeded(history, 100);

        assertTrue(compacted);
        assertEquals(1, c.summarizeCalls.get());

        // 重建后结构：[system] + [user(摘要)] + [assistant(确认)] + [保留的 retainRecent=2 个 user 起算的尾部]
        // 即 1 + 1 + 1 + (2 个 user × 2 行 = 4 条) = 7 条
        assertEquals(7, history.size());
        assertEquals("system", history.get(0).role());
        assertEquals("user", history.get(1).role());
        assertTrue(history.get(1).content().contains("已压缩的历史对话摘要"));
        assertTrue(history.get(1).content().contains("MOCK SUMMARY OF OLD CONTENT"));
        assertEquals("assistant", history.get(2).role());

        // 保留的最后两个 user message 仍是 Q4 / Q5（不是 Q3）
        assertTrue(history.get(3).content().startsWith("Q4"));
        assertTrue(history.get(5).content().startsWith("Q5"));
    }

    /**
     * 切分边界上的 tool_call 与其结果必须成对保留。
     * 拆散会产生孤立的 tool_use 或 tool_result，多数 provider 直接报错。
     */
    @Test
    void preservesToolCallPairAtSplitBoundary() {
        // 故意构造一个尾部带 tool_call/tool_result 的形态，验证不会被切断
        StubCompactor c = new StubCompactor("SUMMARY", 2);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("S"));
        // 旧轮次（应当被压缩）
        history.add(LlmClient.Message.user("OldQ1: " + longText(3_000)));
        history.add(LlmClient.Message.assistant("OldA1"));
        history.add(LlmClient.Message.user("OldQ2"));
        history.add(LlmClient.Message.assistant("OldA2"));
        // 保留的最近两轮，每轮带 tool_call
        history.add(LlmClient.Message.user("RecentQ1"));
        List<LlmClient.ToolCall> tcs1 = List.of(new LlmClient.ToolCall("c1",
                "read_file", "{\"path\":\"a\"}"));
        history.add(LlmClient.Message.assistant(null, null, tcs1));
        history.add(new LlmClient.Message("tool", "file content", null, null, "c1"));
        history.add(LlmClient.Message.assistant("done1"));
        history.add(LlmClient.Message.user("RecentQ2"));
        history.add(LlmClient.Message.assistant("RecentA2"));

        boolean compacted = c.compactIfNeeded(history, 100);

        assertTrue(compacted);
        // 找到摘要后的第一个 user
        int firstUserAfterSummary = -1;
        for (int i = 0; i < history.size(); i++) {
            if ("user".equals(history.get(i).role())
                    && !history.get(i).content().contains("已压缩的历史对话摘要")) {
                firstUserAfterSummary = i;
                break;
            }
        }
        assertTrue(firstUserAfterSummary > 0);
        // splitIdx 必然落在 user 边界，紧随的 assistant(tool_call) 和 tool 配对应该完整保留
        assertEquals("RecentQ1", history.get(firstUserAfterSummary).content());
        assertEquals("assistant", history.get(firstUserAfterSummary + 1).role());
        assertNotNull(history.get(firstUserAfterSummary + 1).toolCalls());
        assertEquals("tool", history.get(firstUserAfterSummary + 2).role());
    }

    /**
     * 摘要为空时放弃压缩，保持原历史。
     */
    @Test
    void emptySummaryAbortsCompaction() {
        StubCompactor c = new StubCompactor("", 2);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("S"));
        for (int i = 0; i < 5; i++) {
            history.add(LlmClient.Message.user("Q" + i + " " + longText(2_000)));
            history.add(LlmClient.Message.assistant("A" + i));
        }
        int before = history.size();

        boolean compacted = c.compactIfNeeded(history, 100);

        assertFalse(compacted);
        assertEquals(before, history.size());
    }

    /**
     * 生成摘要的 LLM 调用失败时不能破坏原历史。
     * 压缩是有损操作，失败必须完整回退。
     */
    @Test
    void llmFailureDoesNotCorruptHistory() {
        StubCompactor c = new StubCompactor(null, 2) {
            @Override
            protected String summarize(List<LlmClient.Message> messages) throws IOException {
                summarizeCalls.incrementAndGet();
                throw new IOException("LLM unavailable");
            }
        };
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("S"));
        for (int i = 0; i < 5; i++) {
            history.add(LlmClient.Message.user("Q" + i + " " + longText(2_000)));
            history.add(LlmClient.Message.assistant("A" + i));
        }
        int before = history.size();

        boolean compacted = c.compactIfNeeded(history, 100);

        assertFalse(compacted);
        assertEquals(before, history.size());
    }

    private static String longText(int chars) {
        StringBuilder sb = new StringBuilder(chars);
        for (int i = 0; i < chars; i++) sb.append('x');
        return sb.toString();
    }

    /** 测试用 stub：summarize 返回固定字符串，避免真实 LLM 依赖。 */
    // ---------- system prompt 的保留（本类唯一承重的安全属性） ----------

    /**
     * 开头有多条 system 时全部原样保留。
     * 只看 index 0 的老写法会把第二条当成普通历史压进摘要。
     */
    @Test
    void keepsEveryLeadingSystemMessage() {
        StubCompactor c = new StubCompactor("SUMMARY", 1);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("SYSTEM_A"));
        history.add(LlmClient.Message.system("SYSTEM_B"));
        for (int i = 0; i < 3; i++) {
            history.add(LlmClient.Message.user("Q" + i));
            history.add(LlmClient.Message.assistant("A" + i));
        }

        assertTrue(c.compactNow(history));

        assertEquals("system", history.get(0).role());
        assertEquals("SYSTEM_A", history.get(0).content());
        assertEquals("system", history.get(1).role());
        assertEquals("SYSTEM_B", history.get(1).content());
        assertEquals(1, history.stream().filter(m -> m.content().contains("SUMMARY")).count());
    }

    /**
     * 历史开头不是 system 时，不能把 system 之外的消息当成「受保护前缀」，
     * 但也不能把真正的 system 压进摘要——这里开头压根没有 system，压缩照常进行。
     */
    @Test
    void handlesHistoryWithoutLeadingSystemMessage() {
        StubCompactor c = new StubCompactor("SUMMARY", 1);
        List<LlmClient.Message> history = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            history.add(LlmClient.Message.user("Q" + i));
            history.add(LlmClient.Message.assistant("A" + i));
        }

        assertTrue(c.compactNow(history));

        assertTrue(history.get(0).content().contains("SUMMARY"));
        assertTrue(history.stream().noneMatch(m -> "system".equals(m.role())));
    }

    /**
     * 承重用例：有人往历史中间插了一条 system，它落在摘要区里。
     * 必须被原样捞出来保留，而不是变成摘要里的一句转述——
     * 工具白名单 / 路径约束 / 审批规则都写在 system 里，降级成转述就不再是约束了。
     */
    @Test
    void hoistsSystemMessageStrandedInsideTheSummarizedRegion() {
        StubCompactor c = new StubCompactor("SUMMARY", 1);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("SYSTEM_PROMPT"));
        history.add(LlmClient.Message.user("Q0"));
        history.add(LlmClient.Message.assistant("A0"));
        history.add(LlmClient.Message.system("MID_SYSTEM_CONSTRAINT"));
        history.add(LlmClient.Message.user("Q1"));
        history.add(LlmClient.Message.assistant("A1"));
        history.add(LlmClient.Message.user("Q2"));
        history.add(LlmClient.Message.assistant("A2"));

        assertTrue(c.compactNow(history));

        List<String> systems = history.stream()
                .filter(m -> "system".equals(m.role()))
                .map(LlmClient.Message::content)
                .toList();
        assertEquals(List.of("SYSTEM_PROMPT", "MID_SYSTEM_CONSTRAINT"), systems,
                "摘要区里的 system 必须原样保留，且排在摘要之前");
        assertTrue(history.get(2).content().contains("SUMMARY"));
        assertFalse(c.lastSummarized.stream().anyMatch(m -> "system".equals(m.role())),
                "system 消息一条都不该被喂给摘要模型");
    }

    // ---------- 原地替换的原子性 ----------

    /**
     * 替换途中抛 Error：历史必须原样还在。
     *
     * <p>conversationHistory 是 Agent 的长生命周期字段，替换失败后留在空列表上的话，
     * 进程还活着、下一轮 run 从「只有一条 system prompt」重开，整段对话静默蒸发。
     * 这里模拟 {@code addAll} 分配数组时 OOM —— 注意它是 Error，
     * 调用点那个 {@code catch (Exception)} 接不住，所以回滚必须做在这一层。</p>
     */
    @Test
    void restoresHistoryWhenInPlaceReplacementFails() {
        StubCompactor c = new StubCompactor("SUMMARY", 1);
        FailOnceOnAddAll history = new FailOnceOnAddAll();
        history.add(LlmClient.Message.system("SYSTEM_PROMPT"));
        for (int i = 0; i < 3; i++) {
            history.add(LlmClient.Message.user("Q" + i));
            history.add(LlmClient.Message.assistant("A" + i));
        }
        List<LlmClient.Message> before = List.copyOf(history);

        assertThrows(OutOfMemoryError.class, () -> c.compactNow(history));

        assertEquals(before, history, "替换失败后历史必须逐条原样还原");
        assertTrue(history.failedOnce, "前置条件：模拟的失败确实发生过");
    }

    /** 替换成功的正常路径不受回滚逻辑影响。 */
    @Test
    void successfulReplacementLeavesNoLeftoverState() {
        StubCompactor c = new StubCompactor("SUMMARY", 1);
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("SYSTEM_PROMPT"));
        for (int i = 0; i < 3; i++) {
            history.add(LlmClient.Message.user("Q" + i));
            history.add(LlmClient.Message.assistant("A" + i));
        }

        assertTrue(c.compactNow(history));

        assertEquals("system", history.get(0).role());
        assertTrue(history.get(1).content().contains("SUMMARY"));
        assertEquals(5, history.size());
    }

    /** 第一次 addAll 抛 OOM，之后（回滚那次）正常工作。 */
    private static final class FailOnceOnAddAll extends ArrayList<LlmClient.Message> {
        private boolean failedOnce;

        @Override
        public boolean addAll(java.util.Collection<? extends LlmClient.Message> c) {
            if (!failedOnce) {
                failedOnce = true;
                throw new OutOfMemoryError("simulated allocation failure during addAll");
            }
            return super.addAll(c);
        }
    }

    private static class StubCompactor extends ConversationHistoryCompactor {
        final AtomicInteger summarizeCalls = new AtomicInteger();
        final List<LlmClient.Message> lastSummarized = new ArrayList<>();
        private final String mockSummary;

        StubCompactor(String mockSummary, int retainRecent) {
            super(null, retainRecent);
            this.mockSummary = mockSummary;
        }

        @Override
        protected String summarize(List<LlmClient.Message> messages) throws IOException {
            summarizeCalls.incrementAndGet();
            lastSummarized.clear();
            lastSummarized.addAll(messages);
            return mockSummary;
        }
    }
}

package com.paicli.memory;

import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClient.Message;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 压缩前先裁较早的大工具结果，最近 3 步原样不动。
 *
 * <p>单条结果在产生时已经有上限，但长任务里几十条结果累加起来照样占满窗口。
 * 较早的结果模型已经用过、结论在后面的回答里，原文随时能重新取，所以可以裁得比刚产生时狠。
 * 改动之前没有这一步：要么直接做一次有损的摘要，要么摘要的输入被大段文件内容占满，
 * 后面用户说的约束被截掉（2026-10-07 用真实压缩代码实测过）。</p>
 */
class ToolResultPruningTest {

    private static final int BIG = 10_000;

    @Test
    void prunesBigResultsOlderThanTheLastThreeStepsOnly() {
        List<Message> history = taskWithReadSteps(5, BIG);
        List<Message> original = List.copyOf(history);

        int pruned = ConversationHistoryCompactor.pruneOldToolResults(history);

        assertEquals(2, pruned, "5 步里只有最早的 2 步可以裁");
        assertEquals(original.size(), history.size(), "消息条数不变");
        for (int step = 1; step <= 2; step++) {
            String content = toolResult(history, step).content();
            assertTrue(content.length() < ConversationHistoryCompactor.PRUNE_THRESHOLD_CHARS, "第 " + step + " 步应被裁短");
            assertTrue(content.startsWith("BEGIN-F" + step), "保留开头");
            assertTrue(content.endsWith("END-F" + step), "保留结尾");
            assertTrue(content.contains("这条较早的工具结果已裁剪"), "告诉模型被裁过、怎么取回");
            assertEquals("call_" + step, toolResult(history, step).toolCallId(), "调用 id 不变，调用和结果仍然成对");
        }
        for (int step = 3; step <= 5; step++) {
            assertEquals(toolResult(original, step), toolResult(history, step), "最近 3 步原样不动：第 " + step + " 步");
        }
        assertEquals(original.get(0), history.get(0), "system 不动");
    }

    @Test
    void smallResultsAreLeftAlone() {
        List<Message> history = taskWithReadSteps(5, 1_000);

        assertEquals(0, ConversationHistoryCompactor.pruneOldToolResults(history));
    }

    @Test
    void pruningTwiceChangesNothing() {
        List<Message> history = taskWithReadSteps(5, BIG);
        ConversationHistoryCompactor.pruneOldToolResults(history);
        List<Message> once = List.copyOf(history);

        assertEquals(0, ConversationHistoryCompactor.pruneOldToolResults(history));
        assertEquals(once, history);
    }

    @Test
    void belowTriggerNothingIsTouched() {
        List<Message> history = taskWithReadSteps(5, BIG);
        List<Message> original = List.copyOf(history);

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(new CapturingClient()).compactWhenNeeded(history, Integer.MAX_VALUE);

        assertFalse(outcome.changed());
        assertEquals(original, history, "没到阈值不能动：改动历史会让提示词缓存失效");
    }

    @Test
    void pruningAloneIsEnoughSoNoSummaryIsMade() {
        List<Message> history = taskWithReadSteps(5, BIG);
        int before = TokenBudget.estimateMessagesTokens(history);
        List<Message> probe = new ArrayList<>(history);
        ConversationHistoryCompactor.pruneOldToolResults(probe);
        int trigger = (before + TokenBudget.estimateMessagesTokens(probe)) / 2;
        CapturingClient model = new CapturingClient();

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(model).compactWhenNeeded(history, trigger);

        assertEquals(2, outcome.prunedToolResults());
        assertFalse(outcome.summarized(), "裁完已降到阈值以下，不该再做有损的摘要");
        assertTrue(model.prompts.isEmpty(), "裁剪不调模型");
        assertTrue(outcome.describe().contains("没有压缩成摘要"), outcome.describe());
    }

    /** 2026-10-07 实测的缺口：几次读大文件之后用户说的约束，摘要模型根本没看到。 */
    @Test
    void summaryInputKeepsTheUserConstraintThatCameAfterBigToolResults() {
        List<Message> history = new ArrayList<>();
        history.add(Message.system("系统提示词"));
        history.add(Message.user("第 1 轮：帮我把用户模块重构一下"));
        for (int i = 1; i <= 4; i++) {
            history.add(Message.assistant("", List.of(new LlmClient.ToolCall("c" + i, "read_file", "{\"path\":\"F" + i + ".java\"}"))));
            history.add(Message.tool("c" + i, "F" + i + ".java 的内容：" + "x".repeat(39_000)));
        }
        history.add(Message.assistant("读完了四个文件，开始改。"));
        history.add(Message.user("第 2 轮：注意，绝对不要改 UserDao.java，它被别的服务依赖"));
        history.add(Message.assistant("明白，UserDao.java 不动。"));
        history.add(Message.user("第 3 轮：先跑一下测试"));
        history.add(Message.assistant("测试通过。"));
        history.add(Message.user("第 4 轮：继续"));
        history.add(Message.assistant("好的。"));
        history.add(Message.user("第 5 轮：把剩下的改完"));
        CapturingClient model = new CapturingClient();

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(model).compactWhenNeeded(history, 0);

        assertTrue(outcome.summarized());
        String prompt = model.prompts.get(0);
        assertTrue(prompt.contains("绝对不要改 UserDao.java"), "用户的约束必须进到摘要的输入里");
        assertTrue(prompt.length() < 20_000, "工具结果只截一小段，摘要输入远小于上限：" + prompt.length());
    }

    /** 一个任务：一条用户消息，然后 steps 步，每步读一个文件。 */
    private static List<Message> taskWithReadSteps(int steps, int resultChars) {
        List<Message> history = new ArrayList<>();
        history.add(Message.system("系统提示词"));
        history.add(Message.user("当前任务：把订单金额从 double 改成 BigDecimal，别动支付回调"));
        for (int step = 1; step <= steps; step++) {
            history.add(Message.assistant("", List.of(new LlmClient.ToolCall("call_" + step, "read_file", "{\"path\":\"F" + step + ".java\"}"))));
            history.add(Message.tool("call_" + step, "BEGIN-F" + step + "\n" + "x".repeat(resultChars) + "\nEND-F" + step));
        }
        return history;
    }

    private static Message toolResult(List<Message> history, int step) {
        return history.stream()
                .filter(m -> "tool".equals(m.role()) && ("call_" + step).equals(m.toolCallId()))
                .findFirst()
                .orElseThrow();
    }

    /** 假的摘要模型：记下收到的提示词，返回固定摘要。 */
    private static final class CapturingClient implements LlmClient {
        private final List<String> prompts = new ArrayList<>();

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            prompts.add(messages.get(messages.size() - 1).content());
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

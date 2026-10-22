package com.paicli.memory;

import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClient.Message;
import com.paicli.llm.LlmClient.ToolCall;
import com.paicli.memory.ConversationHistoryCompactor.SummaryMode;
import com.paicli.runtime.CancellationContext;
import com.paicli.runtime.CancellationToken;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 摘要的 map-reduce 方式（2026-10-20 起是默认）。
 *
 * <p>摘要原文超过 6 万字符时按时间顺序分段摘要再合并，每一段原文都有模型看过。原来的截断方式
 * （truncate，之前的默认）超上限只摘前面，丢掉的是摘要区里较新的那一段，同日从代码里删除。这里守四件事：
 * map-reduce 原文一条不漏、一步不拆；任何一段失败整次压缩作废；原文没超上限时只调一次；
 * 整段发送失败时退回分段摘要，不再截断。</p>
 */
class ConversationHistoryCompactorMapReduceTest {

    /** 每条工具结果的长度：大于摘要里截取的 800 + 400，但小于裁剪阈值 4000，裁剪不会碰它们。 */
    private static final int RESULT_CHARS = 3_000;
    private static final int LONG_STEPS = 120;
    private static final Pattern MAP_PART = Pattern.compile("切开后的第 (\\d+) 部分（共 (\\d+) 部分）");

    @Test
    void mapReduceSummarizesEverySegmentThenMerges() throws IOException {
        FakeSummaryModel model = new FakeSummaryModel();

        String summary = compactor(model, SummaryMode.MAP_REDUCE).summarize(oldRegion(longSession(LONG_STEPS)));

        List<String> mapPrompts = model.mapPrompts();
        List<String> reducePrompts = model.reducePrompts();
        assertTrue(mapPrompts.size() >= 2, "原文超过上限，应当分段：" + mapPrompts.size());
        assertEquals(1, reducePrompts.size(), "各段摘要不长，一次合并就够");
        assertEquals(mapPrompts.size() + 1, model.prompts.size());
        assertEquals("合并#1", summary);

        for (String prompt : mapPrompts) {
            assertFalse(prompt.contains("(超长内容已截断)"), "分段以后不该再有截断");
            assertTrue(prompt.length() < ConversationHistoryCompactor.MAX_SUMMARY_INPUT_CHARS + 2_000,
                    "每段不超过单次输入上限：" + prompt.length());
        }
        for (int step = 1; step <= LONG_STEPS; step++) {
            String id = String.format("%03d", step);
            List<String> holding = promptsContaining(mapPrompts, "A-" + id + "\n");
            assertEquals(1, holding.size(), "第 " + step + " 步应当恰好出现在一段里");
            assertTrue(holding.get(0).contains("R-" + id + "-HEAD") && holding.get(0).contains("R-" + id + "-TAIL"),
                    "第 " + step + " 步的工具结果要和发起它的调用在同一段");
            if (step % 7 == 0) {
                assertTrue(holding.get(0).contains("R-" + id + "b-HEAD"), "并行发起的第二个工具结果也不能被拆走：" + step);
            }
        }
        assertEquals(1, promptsContaining(mapPrompts, "C-END").size(), "摘要区最后一条也要有模型看过");

        String reduce = reducePrompts.get(0);
        int previous = -1;
        for (int part = 1; part <= mapPrompts.size(); part++) {
            int at = reduce.indexOf("【第 " + part + " 部分】\n第" + part + "段的摘要");
            assertTrue(at > previous, "合并时各段按时间顺序排列：第 " + part + " 段");
            previous = at;
        }
    }

    /**
     * 段的边界只会落在「一步」和「一步」之间，所以归组本身要单独测：靠长会话撞边界是碰运气，
     * 边界恰好落在调用和结果之间的概率只有百分之几（变异测试实际漏过一次）。
     */
    @Test
    void groupingKeepsEveryToolCallWithItsResults() {
        List<Message> messages = List.of(
                Message.user("u"),
                Message.assistant("a1", List.of(new ToolCall("c1", "read_file", "{}"), new ToolCall("c2", "grep_code", "{}"))),
                Message.tool("c1", "r1"),
                Message.tool("c2", "r2"),
                Message.assistant("说明"),
                Message.assistant("a2", List.of(new ToolCall("c3", "read_file", "{}"))),
                Message.tool("c3", "r3"));
        List<String> entries = List.of("U|", "A1|", "R1|", "R2|", "TXT|", "A2|", "R3|");

        List<String> units = ConversationHistoryCompactor.groupIntoSteps(messages, entries);

        assertEquals(List.of("U|", "A1|R1|R2|", "TXT|", "A2|R3|"), units);
    }

    @Test
    void chunksAreBalancedBoundedAndLoseNothing() {
        List<String> units = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            units.add(String.valueOf((char) ('a' + i)).repeat(13_000));
        }
        int total = units.stream().mapToInt(String::length).sum();

        List<String> chunks = ConversationHistoryCompactor.splitIntoChunks(units, total);

        assertEquals(3, chunks.size(), "13 万字符按 6 万上限切成 3 段");
        assertEquals(String.join("", units), String.join("", chunks), "按原顺序拼回去一字不差");
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= ConversationHistoryCompactor.MAX_SUMMARY_INPUT_CHARS, "每段不超上限：" + chunk.length());
            assertEquals(0, chunk.length() % 13_000, "边界只落在步与步之间");
        }
    }

    @Test
    void veryLongTranscriptsGetLongerChunksNotMoreCalls() {
        List<String> units = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            units.add("x".repeat(5_000));
        }

        List<String> chunks = ConversationHistoryCompactor.splitIntoChunks(units, 2_000_000);

        assertTrue(chunks.size() <= ConversationHistoryCompactor.MAX_MAP_CHUNKS,
                "200 万字符也不超过 " + ConversationHistoryCompactor.MAX_MAP_CHUNKS + " 段：" + chunks.size());
    }

    @Test
    void mapReduceWithShortHistoryIsExactlyTheSingleCall() throws IOException {
        FakeSummaryModel model = new FakeSummaryModel();

        String summary = compactor(model, SummaryMode.MAP_REDUCE).summarize(oldRegion(longSession(5)));

        assertEquals("单次摘要", summary);
        assertEquals(1, model.prompts.size(), "没超上限就不分段，不多花调用");
        String prompt = model.prompts.get(0);
        assertTrue(prompt.contains("U-000") && prompt.contains("A-005") && prompt.contains("C-END"),
                "原文从头到尾都在这一次调用里");
    }

    @Test
    void segmentsRunConcurrentlyAndKeepTheirOrder() throws IOException {
        FakeSummaryModel model = new FakeSummaryModel() {
            @Override
            String mapAnswer(int part) throws IOException {
                // 第 1 段最慢：完成顺序和提交顺序相反，合并时仍要按提交顺序排。
                sleep(part == 1 ? 400 : 150);
                return super.mapAnswer(part);
            }
        };

        compactor(model, SummaryMode.MAP_REDUCE).summarize(oldRegion(longSession(LONG_STEPS)));

        assertTrue(model.maxInFlight.get() >= 2, "分段摘要应当并发发出：" + model.maxInFlight.get());
        String reduce = model.reducePrompts().get(0);
        assertTrue(reduce.indexOf("第1段的摘要") < reduce.indexOf("第2段的摘要"), reduce);
    }

    @Test
    void everySegmentIsSentAtOnce() throws IOException {
        FakeSummaryModel model = new FakeSummaryModel() {
            @Override
            String mapAnswer(int part) throws IOException {
                sleep(300);
                return super.mapAnswer(part);
            }
        };

        compactor(model, SummaryMode.MAP_REDUCE).summarize(oldRegion(longSession(400)));

        int segments = model.mapPrompts().size();
        assertTrue(segments > 4, "要切出超过原来上限 4 的段数才测得出：" + segments);
        assertEquals(segments, model.maxInFlight.get(), "段数就是并发数：所有段同时发出，不再排队");
    }

    @Test
    void failedSegmentAbortsTheWholeCompaction() {
        FakeSummaryModel model = new FakeSummaryModel() {
            @Override
            String mapAnswer(int part) throws IOException {
                if (part == 2) {
                    throw new IOException("模拟第 2 段调用失败");
                }
                return super.mapAnswer(part);
            }
        };
        List<Message> history = longSession(LONG_STEPS);
        List<Message> original = List.copyOf(history);

        ConversationHistoryCompactor.Outcome outcome = compactor(model, SummaryMode.MAP_REDUCE).compactWhenNeeded(history, 0);

        assertFalse(outcome.summarized(), "缺一段的摘要会静默丢掉那一段，不如不压");
        assertEquals(0, outcome.summaryParts());
        assertEquals(original, history, "失败时 history 原样不动");
        assertTrue(model.reducePrompts().isEmpty(), "有段失败就不再合并");
    }

    @Test
    void blankSegmentAbortsTheWholeCompaction() {
        FakeSummaryModel model = new FakeSummaryModel() {
            @Override
            String mapAnswer(int part) throws IOException {
                return part == 1 ? "  " : super.mapAnswer(part);
            }
        };
        List<Message> history = longSession(LONG_STEPS);
        List<Message> original = List.copyOf(history);

        ConversationHistoryCompactor.Outcome outcome = compactor(model, SummaryMode.MAP_REDUCE).compactWhenNeeded(history, 0);

        assertFalse(outcome.summarized());
        assertEquals(original, history);
    }

    @Test
    void overlongPartialsAreCollapsedBeforeTheFinalMerge() throws IOException {
        FakeSummaryModel model = new FakeSummaryModel() {
            @Override
            String mapAnswer(int part) {
                // 模型写得太长：每段摘要 2.5 万字符，三段拼起来就超过单次输入上限。
                return "第" + part + "段的长摘要 " + "z".repeat(25_000);
            }
        };

        String summary = compactor(model, SummaryMode.MAP_REDUCE).summarize(oldRegion(longSession(LONG_STEPS)));

        List<String> reducePrompts = model.reducePrompts();
        assertTrue(reducePrompts.size() >= 2, "先把相邻几段合并，再做最后一次合并：" + reducePrompts.size());
        for (String prompt : reducePrompts) {
            assertTrue(prompt.length() < ConversationHistoryCompactor.MAX_SUMMARY_INPUT_CHARS + 2_000,
                    "每次合并的输入都不超过单次上限：" + prompt.length());
        }
        assertEquals("合并#" + reducePrompts.size(), summary, "返回的是最后一次合并的结果");
    }

    @Test
    void oversizedSingleStepIsClippedNotDropped() throws IOException {
        List<Message> history = new ArrayList<>();
        history.add(Message.system("系统提示词"));
        history.add(Message.user("GIANT-HEAD 粘进来的一大段日志\n" + "g".repeat(150_000) + "\nGIANT-TAIL"));
        appendSteps(history, 1, 10);
        appendRecentRounds(history);
        FakeSummaryModel model = new FakeSummaryModel();

        compactor(model, SummaryMode.MAP_REDUCE).summarize(oldRegion(history));

        List<String> holding = promptsContaining(model.mapPrompts(), "GIANT-HEAD");
        assertEquals(1, holding.size());
        assertTrue(holding.get(0).contains("GIANT-TAIL"), "超长的一步截成开头 + 结尾，不整步丢掉");
        assertTrue(holding.get(0).contains("这一步的记录过长，已截取"));
        for (String prompt : model.mapPrompts()) {
            assertTrue(prompt.length() < ConversationHistoryCompactor.MAX_SUMMARY_INPUT_CHARS + 2_000,
                    "截过之后每段仍不超过上限：" + prompt.length());
        }
    }

    @Test
    void cancelledRunDoesNotStartSegmentCalls() {
        FakeSummaryModel model = new FakeSummaryModel();
        CancellationToken token = CancellationContext.startRun();
        token.cancel();
        try {
            assertThrows(IOException.class,
                    () -> compactor(model, SummaryMode.MAP_REDUCE).summarize(oldRegion(longSession(LONG_STEPS))));
            assertTrue(model.prompts.isEmpty(), "按了 ESC 之后不该再发分段调用");
        } finally {
            CancellationContext.clear(token);
        }
    }

    @Test
    void outcomeTellsTheUserHowManySegmentsWereMerged() {
        FakeSummaryModel model = new FakeSummaryModel();
        List<Message> history = longSession(LONG_STEPS);

        ConversationHistoryCompactor.Outcome outcome = compactor(model, SummaryMode.MAP_REDUCE).compactWhenNeeded(history, 0);

        assertTrue(outcome.summarized());
        assertEquals(model.mapPrompts().size(), outcome.summaryParts(), "提示里的段数和实际分段一致");
        assertTrue(outcome.describe().contains("分 " + outcome.summaryParts() + " 段摘要后合并为一份"), outcome.describe());
        assertEquals("system", history.get(0).role(), "system 原样留在最前面");
        assertEquals("[已压缩的历史对话摘要]\n合并#1", history.get(1).content());
        assertEquals("最近一轮 3", history.get(history.size() - 1).content(), "最近几轮原样保留");
    }

    @Test
    void failedFullSummaryFallsBackToSegmentsNotTruncation() {
        FakeSummaryModel model = new FakeSummaryModel() {
            @Override
            public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
                // 摘要请求固定两条消息；整段发送带着整段历史
                if (messages.size() > 2) {
                    throw new IOException("模拟：整段请求超出窗口");
                }
                return super.chat(messages, tools);
            }
        };
        List<Message> history = longSession(LONG_STEPS);

        ConversationHistoryCompactor.Outcome outcome = compactor(model, SummaryMode.FULL).compactWhenNeeded(history, 0);

        assertTrue(outcome.summarized());
        assertFalse(model.mapPrompts().isEmpty(), "原文超过上限，整段失败后退回分段摘要");
        for (int step = 1; step <= LONG_STEPS; step++) {
            String id = String.format("%03d", step);
            assertEquals(1, promptsContaining(model.mapPrompts(), "A-" + id + "\n").size(),
                    "第 " + id + " 步应当恰好落在一段里：退回时不能再只摘前面");
        }
        assertEquals("[已压缩的历史对话摘要]\n合并#1", history.get(1).content());
    }

    @Test
    void everySummaryPromptCarriesTheSameRetentionRules() throws IOException {
        FakeSummaryModel model = new FakeSummaryModel();
        List<Message> history = longSession(LONG_STEPS);

        compactor(model, SummaryMode.MAP_REDUCE).compactWhenNeeded(history, 0);
        compactor(model, SummaryMode.MAP_REDUCE).summarize(oldRegion(longSession(5)));

        assertFalse(model.mapPrompts().isEmpty());
        assertFalse(model.reducePrompts().isEmpty());
        for (String prompt : model.prompts) {
            assertTrue(prompt.contains(ConversationHistoryCompactor.RETENTION_RULES),
                    "单次、分段、合并的保留要求必须是同一段，评测比出来的才是方式本身的差别");
        }
        String header = history.get(1).content().lines().findFirst().orElseThrow();
        assertTrue(ConversationHistoryCompactor.RETENTION_RULES.contains("「" + header + "」"),
                "要求里点名的旧摘要开头，必须和压缩后真正写进历史的那一行一致，模型才认得出旧摘要");
    }

    @Test
    void singleSummaryOutcomeWordingIsUnchanged() {
        List<Message> history = longSession(LONG_STEPS);

        ConversationHistoryCompactor.Outcome outcome =
                compactor(new FakeSummaryModel(), SummaryMode.FULL).compactWhenNeeded(history, 0);

        assertEquals(1, outcome.summaryParts());
        assertEquals("已把早期对话压缩为摘要后继续", outcome.describe());
    }

    @Test
    void summaryModeReadsPropertyFirstThenEnvironment() {
        assertEquals(SummaryMode.MAP_REDUCE, SummaryMode.fromSettings("mapreduce", null));
        assertEquals(SummaryMode.MAP_REDUCE, SummaryMode.fromSettings("Map-Reduce", null));
        assertEquals(SummaryMode.FULL, SummaryMode.fromSettings("FULL", null));
        assertEquals(SummaryMode.FULL, SummaryMode.fromSettings(null, "full"));
        assertEquals(SummaryMode.FULL, SummaryMode.fromSettings(" ", "full"), "属性是空白时看环境变量");
        assertEquals(SummaryMode.MAP_REDUCE, SummaryMode.fromSettings("mapreduce", "full"), "系统属性优先");
        assertEquals(SummaryMode.MAP_REDUCE, SummaryMode.fromSettings(null, null), "没设时默认分段摘要（2026-10-20 起）");
        assertEquals(SummaryMode.MAP_REDUCE, SummaryMode.fromSettings("default", null), "写 default 就是当前的默认");
        assertEquals(SummaryMode.MAP_REDUCE, SummaryMode.fromSettings("truncate", null), "截断方式已删除，旧配置按默认处理");
        assertEquals(SummaryMode.MAP_REDUCE, SummaryMode.fromSettings("on", null), "认不出来的值按默认，不能悄悄换成更贵的整段发送");
    }

    @Test
    void compactorWithoutExplicitModeUsesTheDefault() {
        assertEquals(SummaryMode.MAP_REDUCE, new ConversationHistoryCompactor(new FakeSummaryModel(), 3, null).summaryMode());
    }

    // ------------------------------------------------------------------ fixtures

    private static ConversationHistoryCompactor compactor(LlmClient model, SummaryMode mode) {
        return new ConversationHistoryCompactor(model, 3, mode);
    }

    /**
     * 一个长任务：每步读一个文件；每 7 步是一次并行调用两个工具；每 10 步用户补一句话。
     * 最后是三轮最近对话（自动压缩会原样保留它们）。
     */
    private static List<Message> longSession(int steps) {
        List<Message> history = new ArrayList<>();
        history.add(Message.system("系统提示词"));
        history.add(Message.user("U-000 当前任务：把订单金额从 double 改成 BigDecimal"));
        appendSteps(history, 1, steps);
        history.add(Message.assistant("收尾 C-END"));
        appendRecentRounds(history);
        return history;
    }

    private static void appendSteps(List<Message> history, int from, int to) {
        for (int step = from; step <= to; step++) {
            String id = String.format("%03d", step);
            List<ToolCall> calls = new ArrayList<>();
            calls.add(new ToolCall("call_" + id, "read_file", "{\"path\":\"F" + id + ".java\"}"));
            if (step % 7 == 0) {
                calls.add(new ToolCall("call_" + id + "b", "grep_code", "{\"pattern\":\"P" + id + "\"}"));
            }
            history.add(Message.assistant("思考 A-" + id + "\n", calls));
            history.add(Message.tool("call_" + id, "R-" + id + "-HEAD\n" + "x".repeat(RESULT_CHARS) + "\nR-" + id + "-TAIL"));
            if (step % 7 == 0) {
                history.add(Message.tool("call_" + id + "b",
                        "R-" + id + "b-HEAD\n" + "y".repeat(RESULT_CHARS) + "\nR-" + id + "b-TAIL"));
            }
            if (step % 10 == 0) {
                history.add(Message.assistant("阶段小结 B-" + id));
                history.add(Message.user("U-" + id + " 用户补充：别动支付回调"));
            }
        }
    }

    private static void appendRecentRounds(List<Message> history) {
        history.add(Message.user("最近一轮 1"));
        history.add(Message.assistant("好的 1"));
        history.add(Message.user("最近一轮 2"));
        history.add(Message.assistant("好的 2"));
        history.add(Message.user("最近一轮 3"));
    }

    /** 自动压缩会交给摘要的那一段：开头 system 之后、最近三轮之前。 */
    private static List<Message> oldRegion(List<Message> history) {
        int recentStart = -1;
        int usersFromEnd = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).role()) && ++usersFromEnd == 3) {
                recentStart = i;
                break;
            }
        }
        return new ArrayList<>(history.subList(1, recentStart));
    }

    private static List<String> promptsContaining(List<String> prompts, String needle) {
        return prompts.stream().filter(p -> p.contains(needle)).toList();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 假的摘要模型：按提示词类型给固定回答，记下收到的每条提示词。会被并发调用。 */
    private static class FakeSummaryModel implements LlmClient {
        final List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        private final AtomicInteger reduceCalls = new AtomicInteger();

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            String prompt = messages.get(messages.size() - 1).content();
            prompts.add(prompt);
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                return new ChatResponse("assistant", answer(prompt), null, 0, 0);
            } finally {
                inFlight.decrementAndGet();
            }
        }

        private String answer(String prompt) throws IOException {
            Matcher part = MAP_PART.matcher(prompt);
            if (part.find()) {
                return mapAnswer(Integer.parseInt(part.group(1)));
            }
            if (isReduce(prompt)) {
                return "合并#" + reduceCalls.incrementAndGet();
            }
            return "单次摘要";
        }

        String mapAnswer(int part) throws IOException {
            return "第" + part + "段的摘要";
        }

        List<String> mapPrompts() {
            synchronized (prompts) {
                return prompts.stream().filter(p -> MAP_PART.matcher(p).find()).toList();
            }
        }

        List<String> reducePrompts() {
            synchronized (prompts) {
                return prompts.stream().filter(FakeSummaryModel::isReduce).toList();
            }
        }

        private static boolean isReduce(String prompt) {
            return prompt.contains("各部分分别写出的摘要");
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() {
            return "fake-summary";
        }

        @Override
        public String getProviderName() {
            return "fake";
        }
    }
}

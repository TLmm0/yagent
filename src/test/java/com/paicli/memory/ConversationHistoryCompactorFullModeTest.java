package com.paicli.memory;

import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClient.Message;
import com.paicli.llm.LlmClient.ToolCall;
import com.paicli.memory.ConversationHistoryCompactor.SummaryMode;
import com.paicli.runtime.CancellationContext;
import com.paicli.runtime.CancellationToken;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 整段发送（{@link SummaryMode#FULL}）：把旧对话原样发出去，末尾追加一条「请总结」。
 *
 * <p>这种方式省钱的前提是请求前缀和主对话刚发过的逐字相同，提示词缓存才能命中。
 * 压缩流程里先做的那一步裁剪会改掉较早的工具结果，所以必须用裁剪之前的样子拼请求——
 * 这是本类最主要守的一条。</p>
 */
class ConversationHistoryCompactorFullModeTest {

    /** 大于裁剪阈值 4000，较早的这些结果会被裁剪改掉。 */
    private static final int BIG_RESULT_CHARS = 9_000;

    @Test
    void sendsTheUnprunedConversationVerbatimPlusOneInstruction() {
        RecordingModel model = new RecordingModel("整段摘要");
        List<Message> history = session();
        List<Message> original = List.copyOf(history);
        int split = firstRetainedUser(original);

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(model, 3, SummaryMode.FULL).compactWhenNeeded(history, 0);

        assertTrue(outcome.prunedToolResults() > 0, "前提：这次压缩裁剪过工具结果");
        assertTrue(outcome.summarized());
        assertEquals(1, model.requests.size(), "一次调用");
        List<Message> request = model.requests.get(0);
        assertEquals(split + 1, request.size(), "切分点之前的全部消息 + 一条指令");
        assertEquals(original.subList(0, split), request.subList(0, split),
                "前缀必须是裁剪之前的原样，否则命中不了提示词缓存");
        Message instruction = request.get(split);
        assertEquals("user", instruction.role());
        assertTrue(instruction.content().contains("不要调用任何工具"));
        assertTrue(instruction.content().contains(ConversationHistoryCompactor.RETENTION_RULES), "保留要求和单次摘要一致");
        assertNotNull(model.toolsSeen.get(0));
        assertTrue(model.toolsSeen.get(0).isEmpty(), "不带工具定义，模型只能输出文字");
        for (Message m : request) {
            assertFalse(String.valueOf(m.content()).contains("最近一轮"), "最近几轮原样保留，不进摘要请求");
        }
    }

    @Test
    void rebuiltHistoryHasTheSameShapeAsTheOtherModes() {
        List<Message> full = session();
        List<Message> mapReduce = session();

        new ConversationHistoryCompactor(new RecordingModel("摘要"), 3, SummaryMode.FULL).compactWhenNeeded(full, 0);
        new ConversationHistoryCompactor(new RecordingModel("摘要"), 3, SummaryMode.MAP_REDUCE).compactWhenNeeded(mapReduce, 0);

        assertEquals(mapReduce, full, "摘要内容相同时，重建结果逐条相同：区别只在摘要请求里装什么");
        assertEquals("system", full.get(0).role());
        assertEquals("[已压缩的历史对话摘要]\n摘要", full.get(1).content());
    }

    @Test
    void failedCallFallsBackToTheSinglePassSummary() {
        RecordingModel model = new RecordingModel("单次摘要") {
            @Override
            String answer(int call) throws IOException {
                if (call == 1) {
                    throw new IOException("模拟：请求超出窗口");
                }
                return super.answer(call);
            }
        };
        List<Message> history = session();

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(model, 3, SummaryMode.FULL).compactWhenNeeded(history, 0);

        assertTrue(outcome.summarized(), "整段发送失败也要压下来，不能整次放弃");
        assertEquals(2, model.requests.size());
        List<Message> fallback = model.requests.get(1);
        assertEquals(2, fallback.size(), "退回的是单独的两条消息摘要请求");
        assertTrue(fallback.get(1).content().contains("=== 待压缩的对话 ==="));
        assertEquals("[已压缩的历史对话摘要]\n单次摘要", history.get(1).content());
    }

    @Test
    void blankAnswerFallsBackToo() {
        RecordingModel model = new RecordingModel("单次摘要") {
            @Override
            String answer(int call) throws IOException {
                return call == 1 ? "   " : super.answer(call);
            }
        };

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(model, 3, SummaryMode.FULL).compactWhenNeeded(session(), 0);

        assertTrue(outcome.summarized());
        assertEquals(2, model.requests.size());
    }

    @Test
    void interruptedCallDoesNotFallBack() {
        RecordingModel model = new RecordingModel("单次摘要") {
            @Override
            String answer(int call) throws IOException {
                throw new InterruptedIOException("模拟：用户按了 ESC");
            }
        };

        ConversationHistoryCompactor.Outcome outcome =
                new ConversationHistoryCompactor(model, 3, SummaryMode.FULL).compactWhenNeeded(session(), 0);

        assertFalse(outcome.summarized());
        assertEquals(1, model.requests.size(), "取消之后不该再发一次退回请求");
    }

    @Test
    void cancelledRunDoesNotFallBackAfterAnOrdinaryFailure() {
        RecordingModel model = new RecordingModel("单次摘要") {
            @Override
            String answer(int call) throws IOException {
                throw new IOException("模拟：连接被重置");
            }
        };
        CancellationToken token = CancellationContext.startRun();
        token.cancel();
        try {
            ConversationHistoryCompactor.Outcome outcome =
                    new ConversationHistoryCompactor(model, 3, SummaryMode.FULL).compactWhenNeeded(session(), 0);

            assertFalse(outcome.summarized());
            assertEquals(1, model.requests.size());
        } finally {
            CancellationContext.clear(token);
        }
    }

    // ------------------------------------------------------------------ fixtures

    /** 三轮任务，每轮读几个大文件；最后三轮是最近的对话。 */
    private static List<Message> session() {
        List<Message> history = new ArrayList<>();
        history.add(Message.system("系统提示词：你是 yagent"));
        int call = 0;
        for (int round = 1; round <= 3; round++) {
            history.add(Message.user("第 " + round + " 轮：继续改订单模块"));
            for (int step = 1; step <= 3; step++) {
                String id = "c" + (++call);
                history.add(Message.assistant("读文件 " + id, List.of(new ToolCall(id, "read_file", "{\"path\":\"F" + id + ".java\"}"))));
                history.add(Message.tool(id, "BEGIN-" + id + "\n" + "x".repeat(BIG_RESULT_CHARS) + "\nEND-" + id));
            }
            history.add(Message.assistant("第 " + round + " 轮做完了"));
        }
        history.add(Message.user("最近一轮 1"));
        history.add(Message.assistant("好的 1"));
        history.add(Message.user("最近一轮 2"));
        history.add(Message.assistant("好的 2"));
        history.add(Message.user("最近一轮 3"));
        return history;
    }

    private static int firstRetainedUser(List<Message> history) {
        int users = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).role()) && ++users == 3) {
                return i;
            }
        }
        throw new IllegalStateException("fixture 至少要有 3 条 user 消息");
    }

    /** 记下每次请求的完整消息和工具定义，按调用序号给回答。 */
    private static class RecordingModel implements LlmClient {
        final List<List<Message>> requests = new ArrayList<>();
        final List<List<Tool>> toolsSeen = new ArrayList<>();
        private final String reply;

        RecordingModel(String reply) {
            this.reply = reply;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            requests.add(List.copyOf(messages));
            toolsSeen.add(tools);
            return new ChatResponse("assistant", answer(requests.size()), null, 0, 0);
        }

        String answer(int call) throws IOException {
            return reply;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() {
            return "recording";
        }

        @Override
        public String getProviderName() {
            return "recording";
        }
    }
}

package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 收尾闸门在真实 ReAct 循环里的行为，以及它和停滞哨兵的联动。
 *
 * <p>改动之前「本轮没有 tool_calls」直接就是退出条件，所以这两个场景根本不存在：
 * 模型第一次说「已修改」循环就结束了，{@code <no-tools>} 哨兵也永远压不进签名窗口。</p>
 */
class CompletionGateLoopTest {

    /** 声称改了文件但整个 run 没调过写工具 —— 拦下来，注入说明，循环继续。 */
    @Test
    void unverifiedClaimIsBouncedBackIntoTheLoop(@TempDir Path tempDir) {
        RecordingClient llm = new RecordingClient(List.of(
                answer("已修改 Agent.java，补上了缺失的判空。"),
                answer("更正：以上只是建议，我并没有动过任何文件。")));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = new Agent(llm, registry).run("帮我修一下空指针");

        assertEquals(2, llm.messageSnapshots.size(), "闸门应该让循环多跑一轮");
        assertTrue(userMessages(llm, 1).stream()
                        .anyMatch(text -> text.contains("本次运行从未调用过")),
                "第二轮请求里应带上闸门注入的说明");
        // 只交付最后一条回复的入口（Runtime API、微信、评测）全靠这两句：
        // 不说明来源，模型会把提示当成用户质疑去答辩；不要求重写，最后一条就只剩更正说明
        assertTrue(userMessages(llm, 1).stream()
                .anyMatch(text -> text.startsWith(CompletionGate.Decision.ORIGIN_NOTE)
                        && text.contains("把完整的回答重新写一遍")));
        assertTrue(result.contains("并没有动过任何文件"));
    }

    /** 正常收尾不该被打扰：一次工具调用之后老老实实交代结果，闸门放行。 */
    @Test
    void honestFinishIsNotDelayed(@TempDir Path tempDir) {
        LlmClient.ToolCall listDir = new LlmClient.ToolCall("call_1", "list_dir", "{\"path\":\".\"}");
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "", List.of(listDir), 10, 2),
                answer("目录里只有一个空文件夹，没有需要改的东西。")));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = new Agent(llm, registry).run("看看目录里有什么");

        assertEquals(2, llm.messageSnapshots.size(), "不该产生额外轮次");
        assertTrue(result.contains("没有需要改的东西"));
        assertFalse(userMessages(llm, 1).stream().anyMatch(text -> text.contains("收尾检查")));
    }

    /**
     * 哨兵的存在理由：连续三轮被闸门拦下，全程零工具调用。
     * 不记 {@code <no-tools>} 的话签名窗口会停在闸门介入之前，这种纯文本打转永远攒不满周期。
     */
    @Test
    void consecutiveGateRejectionsAccumulateNoToolSentinelAndTripStagnation(@TempDir Path tempDir) {
        RecordingClient llm = new RecordingClient(List.of(
                answer(""),                                                     // EMPTY_RESPONSE
                answer("{\"name\": \"read_file\", \"arguments\": {}}"),         // TEXTUAL_TOOL_CALL
                answer("已修改了配置文件。"),                                    // UNVERIFIED_CLAIM
                answer("抱歉，我没有实际改动任何文件，以上都是设想。")));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = new Agent(llm, registry).run("改一下配置");

        assertEquals(4, llm.messageSnapshots.size());
        List<String> lastRequest = userMessages(llm, 3);
        assertTrue(lastRequest.stream().anyMatch(text -> text.contains("不要返回空内容")));
        assertTrue(lastRequest.stream().anyMatch(text -> text.contains("工具调用通道")));
        assertTrue(lastRequest.stream().anyMatch(text -> text.contains("本次运行从未调用过")));
        assertTrue(lastRequest.stream().anyMatch(text -> text.contains("在重复同一组操作")),
                "三轮 <no-tools> 应当构成周期 1 的循环节并触发停滞提醒");
        assertTrue(result.contains("以上都是设想"));
    }

    /** 关掉开关就完全退回老行为：第一次说完就走。 */
    @Test
    void gateCanBeTurnedOff(@TempDir Path tempDir) {
        String old = System.getProperty(CompletionGate.PROP_ENABLED);
        try {
            System.setProperty(CompletionGate.PROP_ENABLED, "off");
            RecordingClient llm = new RecordingClient(List.of(answer("已修改 Agent.java。")));
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(tempDir.toString());

            String result = new Agent(llm, registry).run("修一下");

            assertEquals(1, llm.messageSnapshots.size());
            assertTrue(result.contains("已修改"));
        } finally {
            if (old == null) {
                System.clearProperty(CompletionGate.PROP_ENABLED);
            } else {
                System.setProperty(CompletionGate.PROP_ENABLED, old);
            }
        }
    }

    private static LlmClient.ChatResponse answer(String content) {
        return new LlmClient.ChatResponse("assistant", content, null, 10, 2);
    }

    private static List<String> userMessages(RecordingClient llm, int requestIndex) {
        return llm.messageSnapshots.get(requestIndex).stream()
                .filter(message -> "user".equals(message.role()))
                .map(LlmClient.Message::content)
                .filter(content -> content != null)
                .toList();
    }

    private static final class RecordingClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Message>> messageSnapshots = new ArrayList<>();

        private RecordingClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            messageSnapshots.add(List.copyOf(messages));
            ChatResponse next = responses.poll();
            if (next == null) {
                throw new IllegalStateException("预期之外的第 " + (messageSnapshots.size()) + " 次 LLM 调用");
            }
            return next;
        }

        @Override
        public String getModelName() {
            return "test-model";
        }

        @Override
        public String getProviderName() {
            return "test";
        }

        @Override
        public boolean supportsTools() {
            return true;
        }
    }
}

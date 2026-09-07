package com.paicli.agent;

import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * spawn_agent 的价值是上下文隔离：子 Agent 读过的东西不回流，主 Agent 只拿摘要。
 * 这些用例守的是让隔离成立的三条约束——只读、不能递归、结果只是一段文字。
 */
class ReadOnlyExplorerTest {

    /**
     * 白名单必须排除 spawn_agent —— 递归防护就靠这一条，没有深度计数器兜底。
     */
    @Test
    void readOnlyToolsetExcludesSpawnAgentAndEveryWriteTool() {
        assertFalse(ReadOnlyExplorer.READ_ONLY_TOOLS.contains(ToolRegistry.SPAWN_AGENT_TOOL),
                "子 Agent 拿到 spawn_agent 就能派生孙 Agent");
        for (String forbidden : List.of("write_file", "execute_command", "create_project",
                "web_search", "web_fetch", "revert_turn", "save_memory")) {
            assertFalse(ReadOnlyExplorer.READ_ONLY_TOOLS.contains(forbidden),
                    "只读子 Agent 不应拿到 " + forbidden);
        }
        assertEquals(List.of("glob_files", "grep_code", "list_dir", "read_file"),
                ReadOnlyExplorer.readOnlyToolNames());
    }

    /**
     * 发给模型的工具定义只保留白名单内的。模型看不见的工具不会被想起来调用，
     * 这是比执行期拒绝更省 token 的一道。
     */
    @Test
    void onlyAllowlistedToolDefinitionsReachTheModel(@TempDir Path tempDir) {
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "查完了。", null, 10, 5)));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        registry.setSubAgentSpawner(task -> "不该被调用");

        new ReadOnlyExplorer(llm, registry).explore("这个项目的记忆存在哪");

        assertEquals(1, llm.toolSnapshots.size());
        List<String> exposed = llm.toolSnapshots.get(0).stream().map(LlmClient.Tool::name).sorted().toList();
        assertEquals(ReadOnlyExplorer.readOnlyToolNames(), exposed,
                "只读子 Agent 只应看到四个只读工具，实际：" + exposed);
    }

    /**
     * 模型绕过工具定义、硬点名单外的工具时，执行前就拒掉，不落到 ToolRegistry。
     */
    @Test
    void toolOutsideAllowlistIsRefusedBeforeExecution(@TempDir Path tempDir) throws IOException {
        Path marker = tempDir.resolve("should-not-exist.txt");
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "",
                        List.of(new LlmClient.ToolCall("call_1",
                                new LlmClient.ToolCall.Function("write_file",
                                        "{\"path\":\"should-not-exist.txt\",\"content\":\"x\"}"))),
                        10, 2),
                new LlmClient.ChatResponse("assistant", "被拒了，我改用 read_file。", null, 10, 5)));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String summary = new ReadOnlyExplorer(llm, registry).explore("试着写个文件");

        assertFalse(Files.exists(marker), "白名单外的写入不能真的落盘");
        assertEquals("被拒了，我改用 read_file。", summary);

        String toolFeedback = llm.lastToolMessages.stream()
                .map(LlmClient.Message::content)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(toolFeedback.contains("不在本子 Agent 的工具白名单内"),
                "拒绝原因要回给模型，让它换手段而不是重试：" + toolFeedback);
    }

    /**
     * 探索过程留在子 Agent 里，主 Agent 只拿到最后那段摘要。
     */
    @Test
    void onlyTheSummaryComesBack(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("notes.md"), "机密细节：" + "x".repeat(5000));
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "",
                        List.of(new LlmClient.ToolCall("call_1",
                                new LlmClient.ToolCall.Function("read_file", "{\"path\":\"notes.md\"}"))),
                        10, 2),
                new LlmClient.ChatResponse("assistant",
                        "结论：记忆存在 notes.md，见 notes.md:1。", null, 10, 5)));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String summary = new ReadOnlyExplorer(llm, registry).explore("记忆存在哪");

        assertEquals("结论：记忆存在 notes.md，见 notes.md:1。", summary);
        assertFalse(summary.contains("xxxx"), "文件正文不应出现在返回给主 Agent 的摘要里");
    }

    /**
     * 硬轮数上限兜住发散的探索；命中后仍交付部分结果，不是抛错。
     */
    @Test
    void runawayExplorationStopsAtTheIterationCap(@TempDir Path tempDir) {
        List<LlmClient.ChatResponse> loop = new ArrayList<>();
        for (int i = 0; i < ReadOnlyExplorer.MAX_ITERATIONS + 2; i++) {
            loop.add(new LlmClient.ChatResponse("assistant", "",
                    List.of(new LlmClient.ToolCall("call_" + i,
                            new LlmClient.ToolCall.Function("list_dir", "{\"path\":\".\"}"))),
                    10, 2));
        }
        loop.add(new LlmClient.ChatResponse("assistant", "只查到了目录结构。", null, 10, 5));
        RecordingClient llm = new RecordingClient(loop);
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String summary = new ReadOnlyExplorer(llm, registry).explore("一直查下去");

        assertTrue(llm.toolSnapshots.size() <= ReadOnlyExplorer.MAX_ITERATIONS + 1,
                "不应超过硬轮数上限加一次收尾，实际调用 " + llm.toolSnapshots.size() + " 次");
        assertTrue(llm.toolSnapshots.get(llm.toolSnapshots.size() - 1).isEmpty(),
                "收尾调用不得暴露工具");
        assertTrue(summary != null && !summary.isBlank(), "命中上限也要交付部分结果");
    }

    /** 记录每次调用暴露了哪些工具，以及最后一轮回填给模型的 tool 消息。 */
    private static final class RecordingClient extends GLMClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Tool>> toolSnapshots = new ArrayList<>();
        private List<Message> lastToolMessages = List.of();

        private RecordingClient(List<ChatResponse> responses) {
            super("test-key");
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            toolSnapshots.add(tools == null ? List.of() : List.copyOf(tools));
            lastToolMessages = messages.stream()
                    .filter(m -> "tool".equals(m.role()))
                    .toList();
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
        }
    }
}

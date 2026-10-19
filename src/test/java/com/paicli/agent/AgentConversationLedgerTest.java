package com.paicli.agent;

import com.paicli.history.ConversationLedger;
import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentConversationLedgerTest {

    /**
     * ReAct 路径的账本完整保留 tool 协议消息与最终推理内容。
     * 账本是原始记录，比发给模型的投影视图更全。
     */
    @Test
    void reactLedgerPreservesToolProtocolAndFinalReasoning(@TempDir Path tempDir) throws Exception {
        LlmClient.ToolCall toolCall = new LlmClient.ToolCall(
                "call-1",
                "read_file", "{\"path\":\"README.md\"}");
        QueueClient llm = new QueueClient(List.of(
                new LlmClient.ChatResponse(
                        "assistant", "先读取文件", "tool reasoning", List.of(toolCall), 10, 3),
                new LlmClient.ChatResponse(
                        "assistant", "最终答案", "final reasoning", null, 12, 4)
        ));
        StubToolRegistry registry = new StubToolRegistry();
        registry.setProjectPath(tempDir.toString());
        ConversationLedger ledger =
                ConversationLedger.open(tempDir.resolve("history"), "react-session");
        Agent agent = new Agent(llm, registry);
        agent.setConversationLedger(ledger);

        assertTrue(agent.run("读取 README").contains("最终答案"));

        List<ConversationLedger.Entry> entries = ledger.readAll();
        ConversationLedger.Entry callEntry = entries.stream()
                .filter(entry -> "tool_call".equals(entry.event()))
                .findFirst()
                .orElseThrow();
        ConversationLedger.Entry resultEntry = entries.stream()
                .filter(entry -> "tool_result".equals(entry.event()))
                .findFirst()
                .orElseThrow();
        ConversationLedger.Entry finalEntry = entries.stream()
                .filter(entry -> "assistant".equals(entry.event())
                        && "最终答案".equals(entry.message().content()))
                .findFirst()
                .orElseThrow();

        assertEquals("tool reasoning", callEntry.message().reasoningContent());
        assertEquals("call-1", callEntry.message().toolCalls().get(0).id());
        assertEquals("call-1", resultEntry.message().toolCallId());
        assertEquals("raw tool result", resultEntry.message().content());
        assertEquals("final reasoning", finalEntry.message().reasoningContent());
        assertEquals("react", finalEntry.mode());
        assertEquals("agent", finalEntry.actor());
    }

    /**
     * /clear 和压缩只改发给模型的视图，不动账本。
     * 这是账本可信的前提：交互操作不能抹掉历史。
     */
    @Test
    void clearAndCompactionOnlyMutateDeliveryView(@TempDir Path tempDir) throws Exception {
        QueueClient llm = new QueueClient(List.of(
                new LlmClient.ChatResponse("assistant", "answer-1", "reason-1", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "answer-2", "reason-2", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "summary", null, null, 10, 2)
        ));
        StubToolRegistry registry = new StubToolRegistry();
        registry.setProjectPath(tempDir.toString());
        ConversationLedger ledger =
                ConversationLedger.open(tempDir.resolve("history"), "view-mutations");
        Agent agent = new Agent(llm, registry);
        agent.setConversationLedger(ledger);

        agent.run("turn one");
        agent.run("turn two");
        byte[] beforeCompaction = Files.readAllBytes(ledger.file());

        Agent.CompactionResult result = agent.compactHistoryNow();
        assertTrue(result.compacted());
        byte[] afterCompaction = Files.readAllBytes(ledger.file());
        assertArrayEquals(
                beforeCompaction,
                Arrays.copyOf(afterCompaction, beforeCompaction.length));
        assertTrue(ledger.readAll().stream()
                .anyMatch(entry -> "compaction".equals(entry.event())));

        byte[] beforeClear = Files.readAllBytes(ledger.file());
        agent.clearHistory();
        byte[] afterClear = Files.readAllBytes(ledger.file());
        assertArrayEquals(beforeClear, Arrays.copyOf(afterClear, beforeClear.length));
        assertTrue(ledger.readAll().stream()
                .anyMatch(entry -> "history_clear".equals(entry.event())));
        assertEquals(1, agent.getConversationHistory().size());
        assertEquals("system", agent.getConversationHistory().get(0).role());
    }

    /**
     * /plan 的规划和执行都跑在同一个 Agent 上，两段都写进同一份账本，计划正文和它的推理都留得下来。
     */
    @Test
    void planModeWritesBothPhasesIntoTheSharedLedger(@TempDir Path tempDir) throws Exception {
        QueueClient llm = new QueueClient(List.of(
                new LlmClient.ChatResponse(
                        "assistant", "计划：只整理 README 的目录", "plan reasoning", null, 10, 2),
                new LlmClient.ChatResponse(
                        "assistant", "按计划处理完毕", "execute reasoning", null, 10, 2)
        ));
        StubToolRegistry registry = new StubToolRegistry();
        registry.setProjectPath(tempDir.toString());
        ConversationLedger ledger =
                ConversationLedger.open(tempDir.resolve("history"), "plan-session");
        Agent agent = new Agent(llm, registry);
        agent.setConversationLedger(ledger);
        PrintStream output = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

        new PlanModeRunner(agent, (goal, plan) -> PlanModeRunner.ReviewDecision.execute(), output, "只读规划")
                .run("整理 README");

        List<ConversationLedger.Entry> entries = ledger.readAll();
        ConversationLedger.Entry planEntry = entries.stream()
                .filter(entry -> "assistant".equals(entry.event())
                        && "计划：只整理 README 的目录".equals(entry.message().content()))
                .findFirst()
                .orElseThrow();
        assertEquals("plan reasoning", planEntry.message().reasoningContent());
        assertTrue(entries.stream().anyMatch(entry -> "assistant".equals(entry.event())
                && "按计划处理完毕".equals(entry.message().content())));
    }

    private static final class StubToolRegistry extends ToolRegistry {
        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations,
                                                      java.util.function.Consumer<ToolExecutionResult> onFinished) {
            ToolInvocation invocation = invocations.get(0);
            return List.of(new ToolExecutionResult(
                    invocation.id(),
                    invocation.name(),
                    invocation.argumentsJson(),
                    "raw tool result",
                    1L,
                    false,
                    List.of()));
        }
    }

    private static final class QueueClient implements LlmClient {
        private final Queue<ChatResponse> responses;

        private QueueClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools,
                                 StreamListener listener) throws IOException {
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("missing response");
            }
            return response;
        }

        @Override
        public String getModelName() {
            return "test-model";
        }

        @Override
        public String getProviderName() {
            return "test-provider";
        }
    }
}

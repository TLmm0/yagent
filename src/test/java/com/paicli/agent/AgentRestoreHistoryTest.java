package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code /resume} 把回放结果塞回 Agent 的那一步。 */
class AgentRestoreHistoryTest {

    @Test
    void restoreKeepsCurrentSystemPromptAndDropsTheLedgerOne(@TempDir Path tempDir) {
        Agent agent = newAgent(tempDir);
        LlmClient.Message currentSystem = agent.getConversationHistory().get(0);

        Agent.RestoreResult result = agent.restoreConversationHistory(List.of(
                LlmClient.Message.system("STALE_SYSTEM_PROMPT_FROM_LEDGER"),
                LlmClient.Message.user("Q1"),
                LlmClient.Message.assistant("A1")));

        List<LlmClient.Message> history = agent.getConversationHistory();
        assertEquals(3, history.size());
        assertEquals(2, result.restoredMessages());
        assertEquals(currentSystem.content(), history.get(0).content(),
                "system prompt 必须用当前会话那条：账本里那条嵌着过期的记忆 / MCP / skill 索引");
        assertFalse(history.stream()
                        .anyMatch(m -> "STALE_SYSTEM_PROMPT_FROM_LEDGER".equals(m.content())),
                "账本里的旧 system 不能混进来");
        assertEquals("Q1", history.get(1).content());
        assertEquals("A1", history.get(2).content());
    }

    @Test
    void restoreReplacesRatherThanAppends(@TempDir Path tempDir) {
        Agent agent = newAgent(tempDir);
        agent.restoreConversationHistory(List.of(LlmClient.Message.user("FIRST")));
        agent.restoreConversationHistory(List.of(LlmClient.Message.user("SECOND")));

        List<LlmClient.Message> history = agent.getConversationHistory();
        assertEquals(2, history.size());
        assertTrue(history.stream().noneMatch(m -> "FIRST".equals(m.content())));
        assertEquals("SECOND", history.get(1).content());
    }

    @Test
    void restoringNothingLeavesOnlyTheSystemPrompt(@TempDir Path tempDir) {
        Agent agent = newAgent(tempDir);

        Agent.RestoreResult result = agent.restoreConversationHistory(List.of());

        assertEquals(0, result.restoredMessages());
        assertEquals(1, agent.getConversationHistory().size());
        assertEquals("system", agent.getConversationHistory().get(0).role());
    }

    private static Agent newAgent(Path tempDir) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        return new Agent(new StubClient(), registry);
    }

    private static final class StubClient implements LlmClient {
        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            return new ChatResponse("assistant", "ok", null, 1, 1);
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

package com.paicli.history;

import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationReplayTest {

    private static ConversationLedger.Entry entry(long seq, String event, String mode,
                                                  String source, LlmClient.Message message) {
        return new ConversationLedger.Entry(1, "s1", seq, seq, event, mode, "agent", source, message, Map.of());
    }

    @Test
    void replaysMessagesInSequenceOrder() {
        List<ConversationLedger.Entry> entries = List.of(
                entry(2, "assistant", "react", "llm_response", LlmClient.Message.assistant("A1")),
                entry(0, "system", "react", "session_attach", LlmClient.Message.system("SYS")),
                entry(1, "user", "react", "user_input", LlmClient.Message.user("Q1")));

        ConversationReplay.Result result = ConversationReplay.replay(entries);

        assertEquals(List.of("system", "user", "assistant"),
                result.messages().stream().map(LlmClient.Message::role).toList());
        assertEquals("SYS", result.messages().get(0).content());
    }

    /** 同一个账本里混着 plan / subagent 的消息，它们属于各自独立的历史，不能灌进主对话。 */
    @Test
    void skipsMessagesFromOtherModes() {
        List<ConversationLedger.Entry> entries = List.of(
                entry(0, "system", "react", "session_attach", LlmClient.Message.system("SYS")),
                entry(1, "user", "react", "user_input", LlmClient.Message.user("Q1")),
                entry(2, "user", "subagent", "user_input", LlmClient.Message.user("SUB_TASK")),
                entry(3, "assistant", "plan", "llm_response", LlmClient.Message.assistant("PLAN")),
                entry(4, "assistant", "react", "llm_response", LlmClient.Message.assistant("A1")));

        ConversationReplay.Result result = ConversationReplay.replay(entries);

        assertEquals(3, result.messages().size());
        assertEquals(2, result.skippedOtherModes());
        assertFalse(result.messages().stream()
                .anyMatch(m -> "SUB_TASK".equals(m.content()) || "PLAN".equals(m.content())));
    }

    /** system 消息是替换 index 0，不是往后追加——否则每轮刷新都会多出一条。 */
    @Test
    void systemRefreshReplacesIndexZeroInsteadOfAppending() {
        List<ConversationLedger.Entry> entries = List.of(
                entry(0, "system", "react", "session_attach", LlmClient.Message.system("SYS_V1")),
                entry(1, "user", "react", "user_input", LlmClient.Message.user("Q1")),
                entry(2, "system", "react", "memory_context_refresh", LlmClient.Message.system("SYS_V2")),
                entry(3, "user", "react", "user_input", LlmClient.Message.user("Q2")));

        ConversationReplay.Result result = ConversationReplay.replay(entries);

        assertEquals(3, result.messages().size());
        assertEquals("SYS_V2", result.messages().get(0).content(), "应当保留最后一次刷新的 system");
        assertEquals(1, result.messages().stream().filter(m -> "system".equals(m.role())).count());
    }

    /** 长期记忆的变化通知不恢复：恢复后会按当前记忆重新生成完整索引，旧通知只会和它打架。 */
    @Test
    void skipsMemoryUpdateNotices() {
        List<ConversationLedger.Entry> entries = List.of(
                entry(0, "system", "react", "session_attach", LlmClient.Message.system("SYS")),
                entry(1, "user", "react", "user_input", LlmClient.Message.user("Q1")),
                entry(2, "assistant", "react", "llm_response", LlmClient.Message.assistant("A1")),
                entry(3, "user", "react", ConversationReplay.MEMORY_UPDATE_SOURCE,
                        LlmClient.Message.user("（长期记忆有更新：……）")),
                entry(4, "user", "react", "user_input", LlmClient.Message.user("Q2")));

        ConversationReplay.Result result = ConversationReplay.replay(entries);

        assertEquals(List.of("SYS", "Q1", "A1", "Q2"),
                result.messages().stream().map(LlmClient.Message::content).toList());
    }

    /** /clear 之后只恢复清空后的内容，否则 /clear 等于白做。 */
    @Test
    void historyClearResetsAccumulatedMessages() {
        List<ConversationLedger.Entry> entries = List.of(
                entry(0, "system", "react", "session_attach", LlmClient.Message.system("SYS")),
                entry(1, "user", "react", "user_input", LlmClient.Message.user("BEFORE_CLEAR")),
                entry(2, "history_clear", "react", "slash_clear", null),
                entry(3, "system", "react", "history_reset", LlmClient.Message.system("SYS2")),
                entry(4, "user", "react", "user_input", LlmClient.Message.user("AFTER_CLEAR")));

        ConversationReplay.Result result = ConversationReplay.replay(entries);

        assertEquals(1, result.clearedTimes());
        assertEquals(2, result.messages().size());
        assertEquals("SYS2", result.messages().get(0).content());
        assertEquals("AFTER_CLEAR", result.messages().get(1).content());
    }

    /**
     * compaction 事件只有计数没有消息体，重建不出压缩后的样子，所以直接忽略，
     * 回放出压缩<b>之前</b>的完整历史。这比缺一块更安全——下一轮开头的自动压缩会重新收。
     */
    @Test
    void compactionEventsAreIgnoredAndReportedAsSuch() {
        List<ConversationLedger.Entry> entries = List.of(
                entry(0, "system", "react", "session_attach", LlmClient.Message.system("SYS")),
                entry(1, "user", "react", "user_input", LlmClient.Message.user("Q1")),
                entry(2, "compaction", "react", "automatic", null),
                entry(3, "user", "react", "user_input", LlmClient.Message.user("Q2")));

        ConversationReplay.Result result = ConversationReplay.replay(entries);

        assertEquals(1, result.ignoredCompactions());
        assertEquals(3, result.messages().size(), "压缩前的消息必须都在");
        assertTrue(result.messages().stream().anyMatch(m -> "Q1".equals(m.content())));
    }

    /**
     * 带工具调用的 assistant 保留 reasoning（DeepSeek / Kimi 要求随下一轮带回），
     * 纯文本收尾那条要剥掉——活着的那份历史里它就是不带 reasoning 的。
     */
    @Test
    void stripsReasoningOnlyFromTheFinalAssistantMessage() {
        LlmClient.ToolCall call = new LlmClient.ToolCall("c1", "read_file", "{}");
        List<ConversationLedger.Entry> entries = List.of(
                entry(0, "system", "react", "session_attach", LlmClient.Message.system("SYS")),
                entry(1, "user", "react", "user_input", LlmClient.Message.user("Q1")),
                entry(2, "tool_call", "react", "llm_response",
                        LlmClient.Message.assistant("THINKING", "", List.of(call))),
                entry(3, "tool_result", "react", "tool_execution", LlmClient.Message.tool("c1", "RESULT")),
                entry(4, "assistant", "react", "llm_response",
                        LlmClient.Message.assistant("FINAL_THINKING", "ANSWER")));

        ConversationReplay.Result result = ConversationReplay.replay(entries);

        LlmClient.Message toolCallMessage = result.messages().get(2);
        assertEquals("THINKING", toolCallMessage.reasoningContent(), "工具调用轮的 reasoning 必须留着");
        assertNotNull(toolCallMessage.toolCalls());

        LlmClient.Message toolResult = result.messages().get(3);
        assertEquals("c1", toolResult.toolCallId());

        LlmClient.Message finalMessage = result.messages().get(4);
        assertEquals("ANSWER", finalMessage.content());
        assertNull(finalMessage.reasoningContent(), "收尾那条的 reasoning 不进历史，回放也不该带");
    }

    @Test
    void listsAndResolvesSessionsFromDisk(@TempDir Path tempDir) throws IOException {
        ConversationLedger ledger = ConversationLedger.open(tempDir, "session-aaa-111");
        ledger.appendMessage("react", "agent", "session_attach", LlmClient.Message.system("SYS"));
        ledger.appendMessage("react", "agent", "user_input", LlmClient.Message.user("用户输入：帮我看看这个 bug"));
        ledger.appendMessage("react", "agent", "llm_response", LlmClient.Message.assistant("好的"));

        List<ConversationReplay.SessionSummary> sessions =
                ConversationReplay.listSessions(tempDir, 10);

        assertEquals(1, sessions.size());
        ConversationReplay.SessionSummary summary = sessions.get(0);
        assertEquals("session-aaa-111", summary.sessionId());
        assertEquals(1, summary.userTurns());
        assertEquals(3, summary.restorableMessages());
        assertEquals("帮我看看这个 bug", summary.preview(), "展示时应剥掉「用户输入：」前缀");

        assertEquals(summary.file(), ConversationReplay.resolveSession(tempDir, "session-aaa"));
        assertNull(ConversationReplay.resolveSession(tempDir, "nope"));
    }

    /** 前缀撞车时不猜，返回 null 让调用方提示用户给更长的前缀。 */
    @Test
    void ambiguousPrefixResolvesToNothing(@TempDir Path tempDir) throws IOException {
        for (String id : List.of("session-dup-1", "session-dup-2")) {
            ConversationLedger ledger = ConversationLedger.open(tempDir, id);
            ledger.appendMessage("react", "agent", "user_input", LlmClient.Message.user("Q"));
        }

        assertNull(ConversationReplay.resolveSession(tempDir, "session-dup"));
        assertEquals(2, ConversationReplay.countMatches(tempDir, "session-dup"));
        assertNotNull(ConversationReplay.resolveSession(tempDir, "session-dup-1"));
    }

    @Test
    void emptyDirectoryYieldsEmptyListing(@TempDir Path tempDir) throws IOException {
        assertTrue(ConversationReplay.listSessions(tempDir, 10).isEmpty());
        assertNull(ConversationReplay.resolveSession(tempDir, "anything"));
    }
}

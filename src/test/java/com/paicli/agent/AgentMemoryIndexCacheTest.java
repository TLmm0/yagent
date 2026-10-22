package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.memory.MemoryManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
 * 长期记忆中途变了，下一轮请求的前缀也不能变：system prompt 一字不差，变化作为一条通知追加在后面。
 * 前缀一变，提示词缓存从那里往后整段作废——长对话里说一句「记住……」，全部历史就要按原价重算。
 */
class AgentMemoryIndexCacheTest {
    private static final String NOTICE_MARK = "长期记忆有更新";

    @TempDir
    Path tempDir;

    private String oldMemoryDir;

    @BeforeEach
    void isolateMemoryFile() {
        oldMemoryDir = System.getProperty("paicli.memory.dir");
        System.setProperty("paicli.memory.dir", tempDir.toString());
    }

    @AfterEach
    void restoreMemoryDir() {
        if (oldMemoryDir == null) {
            System.clearProperty("paicli.memory.dir");
        } else {
            System.setProperty("paicli.memory.dir", oldMemoryDir);
        }
    }

    /** 两轮之间用 /save 存了一条：第二轮请求以第一轮的消息原样开头，新记忆作为通知紧挨在用户输入前面。 */
    @Test
    void memorySavedBetweenTurnsKeepsTheRequestPrefixStable() {
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "好的", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "收到", null, 10, 2)));
        Agent agent = new Agent(llm);
        agent.getMemoryManager().storeFact("跑测试要带 -DskipTests=false", "global");

        agent.run("第一轮");
        agent.getMemoryManager().storeFact("回答一律用中文", "global");
        agent.run("第二轮");

        List<LlmClient.Message> first = llm.requests().get(0);
        List<LlmClient.Message> second = llm.requests().get(1);
        assertTrue(first.get(0).content().contains("跑测试要带 -DskipTests=false"), "前提：第一轮带着记忆索引");
        assertEquals(first, second.subList(0, first.size()), "第二轮请求必须以第一轮的消息原样开头");
        assertFalse(second.get(0).content().contains("回答一律用中文"), "新记忆不能改写 system prompt");

        LlmClient.Message notice = second.get(second.size() - 2);
        assertEquals("user", notice.role());
        assertTrue(notice.content().contains(NOTICE_MARK), notice.content());
        assertTrue(notice.content().contains("回答一律用中文"), notice.content());
        assertEquals("第二轮", second.get(second.size() - 1).content());
    }

    /** 模型自己用 save_memory 存的，工具结果里已经有原文：下一轮既不通知，也不改 system prompt。 */
    @Test
    void ownSaveMemoryCallIsNotAnnouncedAgain() {
        LlmClient.ToolCall save = new LlmClient.ToolCall("call_1", "save_memory",
                "{\"fact\":\"回答一律用中文\",\"scope\":\"global\",\"type\":\"feedback\",\"replaces\":\"none\"}");
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "", List.of(save), 10, 2),
                new LlmClient.ChatResponse("assistant", "已记住", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "收到", null, 10, 2)));
        Agent agent = new Agent(llm);

        agent.run("记住：回答一律用中文");
        agent.run("第二轮");

        assertTrue(agent.getMemoryManager().listLongTerm().stream()
                .anyMatch(entry -> "回答一律用中文".equals(entry.getContent())), "前提：确实存进去了");
        List<LlmClient.Message> last = llm.requests().get(2);
        assertEquals(llm.requests().get(0).get(0), last.get(0), "system prompt 不能变");
        assertTrue(last.stream().noneMatch(message -> contains(message, NOTICE_MARK)), last.toString());
    }

    /** 删掉的记忆要立刻离开 system prompt，不能留在那里再补一句「别用它」。 */
    @Test
    void deletedMemoryLeavesTheSystemPromptRightAway() {
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "好的", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "收到", null, 10, 2)));
        Agent agent = new Agent(llm);
        MemoryManager memory = agent.getMemoryManager();
        memory.storeFact("这条记错了", "global");
        String wrongId = memory.listLongTerm().get(0).getId();

        agent.run("第一轮");
        memory.deleteLongTerm(wrongId);
        agent.run("第二轮");

        assertTrue(llm.requests().get(0).get(0).content().contains("这条记错了"));
        assertFalse(llm.requests().get(1).get(0).content().contains("这条记错了"));
    }

    /** 压缩之后缓存本来就作废了：索引按当前记忆重新生成，压缩前存的那条不再单独通知。 */
    @Test
    void compactionRegeneratesTheIndexWithChangesMadeMeanwhile() {
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "答一", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "答二", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "前两轮的摘要", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "答三", null, 10, 2)));
        Agent agent = new Agent(llm);

        agent.run("第一轮");
        agent.run("第二轮");
        agent.getMemoryManager().storeFact("回答一律用中文", "global");
        assertTrue(agent.compactHistoryNow().compacted(), "前提：压缩确实发生了");
        assertTrue(agent.getConversationHistory().get(0).content().contains("回答一律用中文"));

        agent.run("第三轮");
        List<LlmClient.Message> last = llm.requests().get(llm.requests().size() - 1);
        assertTrue(last.stream().noneMatch(message -> contains(message, NOTICE_MARK)), last.toString());
    }

    /** /resume 换成了另一段对话：索引按当前记忆重新生成，不再拿上一段对话的快照比对。 */
    @Test
    void resumeRegeneratesTheIndexForTheRestoredConversation() {
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "答一", null, 10, 2),
                new LlmClient.ChatResponse("assistant", "答二", null, 10, 2)));
        Agent agent = new Agent(llm);

        agent.run("第一轮");
        agent.getMemoryManager().storeFact("回答一律用中文", "global");
        agent.restoreConversationHistory(List.of(
                LlmClient.Message.user("旧会话的问题"),
                LlmClient.Message.assistant("旧会话的回答")));
        agent.run("恢复后的第一轮");

        List<LlmClient.Message> request = llm.requests().get(1);
        assertTrue(request.get(0).content().contains("回答一律用中文"), request.get(0).content());
        assertTrue(request.stream().noneMatch(message -> contains(message, NOTICE_MARK)), request.toString());
    }

    private static boolean contains(LlmClient.Message message, String text) {
        return message.content() != null && message.content().contains(text);
    }

    private static final class RecordingClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Message>> requests = new ArrayList<>();

        private RecordingClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            requests.add(List.copyOf(messages));
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
        }

        @Override
        public String getModelName() {
            return "test-model";
        }

        @Override
        public String getProviderName() {
            return "test";
        }

        private List<List<Message>> requests() {
            return requests;
        }
    }
}

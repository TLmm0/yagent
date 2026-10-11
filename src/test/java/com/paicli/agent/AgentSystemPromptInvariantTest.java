package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「system prompt 固定在 conversationHistory[0]」这条不变量的回归守卫。
 *
 * <p>每轮开头刷新 system prompt 原本是裸 {@code set(0, …)}，等于无条件断言 index 0 是 system。
 * 这条不变量今天成立，但没有任何地方强制它；一旦被破坏，{@code set} 会把 index 0 上的东西
 * 静默覆盖掉——最坏情况是刚压缩出来的那条摘要，表面上 system prompt「自己恢复了」，
 * 实际赔进去一整段上下文，事后完全追不到原因。</p>
 *
 * <p>所以改成了「位置对就替换，不对就插入」。这个用例用反射制造出被破坏的状态，
 * 守的就是：以后谁把它简化回 {@code set(0, …)}，这里会红。</p>
 */
class AgentSystemPromptInvariantTest {

    private static final String SENTINEL = "PRE_EXISTING_MESSAGE_THAT_MUST_SURVIVE";

    @Test
    void refreshingSystemPromptNeverOverwritesANonSystemHead(@TempDir Path tempDir) throws Exception {
        RecordingClient llm = new RecordingClient("看了一下，这里没什么需要动的。");
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        Agent agent = new Agent(llm, registry);

        // 人为破坏不变量：把一条 user 消息顶到 index 0，真正的 system 被挤到 index 1
        List<LlmClient.Message> live = liveHistory(agent);
        assertEquals("system", live.get(0).role(), "前置条件：初始状态下 index 0 应当是 system");
        live.add(0, LlmClient.Message.user(SENTINEL));

        agent.run("随便看看");

        List<LlmClient.Message> after = agent.getConversationHistory();
        assertEquals("system", after.get(0).role(),
                "刷新之后 index 0 必须重新是 system");
        assertTrue(after.stream()
                        .anyMatch(m -> SENTINEL.equals(m.content())),
                "被顶到 index 0 的那条消息必须原样还在，不能被 set(0, …) 覆盖掉");
        assertEquals(2, after.stream().filter(m -> "system".equals(m.role())).count(),
                "插入而不是覆盖，原来的 system 也应当还在");
    }

    @SuppressWarnings("unchecked")
    private static List<LlmClient.Message> liveHistory(Agent agent) throws Exception {
        Field field = Agent.class.getDeclaredField("conversationHistory");
        field.setAccessible(true);
        return (List<LlmClient.Message>) field.get(agent);
    }

    private static final class RecordingClient implements LlmClient {
        private final String answer;

        private RecordingClient(String answer) {
            this.answer = answer;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            return new ChatResponse("assistant", answer, null, 10, 2);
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

package com.paicli.agent;

import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClient;
import com.paicli.memory.MemoryEntry;
import com.paicli.tool.ExpandedInput;
import com.paicli.tool.SubmittedInput;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentMemoryHintTest {

    @TempDir
    Path tempDir;

    /**
     * 用户明确说记一下时，把站点级浏览器偏好存进长期记忆（global 作用域）。
     * 对照组在同一个用例里：前一句普通请求不产生任何长期记忆。
     */
    @Test
    void explicitChromeRememberRequestStoresSitePreferenceInLongTermMemory() {
        String oldMemoryDir = System.getProperty("paicli.memory.dir");
        System.setProperty("paicli.memory.dir", tempDir.toString());
        try {
            StubGLMClient llmClient = new StubGLMClient(List.of(
                    new LlmClient.ChatResponse("assistant", "已打开链接。", null, 20, 10),
                    new LlmClient.ChatResponse("assistant", "已记住。", null, 20, 10)
            ));
            Agent agent = new Agent(llmClient);

            agent.run("打开 https://www.yuque.com/team-docs/guide 这个语雀文档");
            assertEquals(0, agent.getMemoryManager().getLongTermMemory().size());

            agent.run("你可以直接复用我已经登录的Chrome，记一下");

            List<String> facts = agent.getMemoryManager().getLongTermMemory().getAll().stream()
                    .map(MemoryEntry::getContent)
                    .toList();
            assertTrue(facts.contains("访问 yuque.com（语雀）时优先复用用户已登录的 Chrome 登录态。"));
            assertEquals("global", agent.getMemoryManager().getLongTermMemory().getAll().get(0).getMetadata().get("scope"));
        } finally {
            if (oldMemoryDir == null) {
                System.clearProperty("paicli.memory.dir");
            } else {
                System.setProperty("paicli.memory.dir", oldMemoryDir);
            }
        }
    }

    /**
     * 工具结果里的第三方 URL 不能被当成用户授权的域名。
     * 用户从没提过 tracker.example，它只出现在 read_file 读回来的文件正文里，
     * 存进长期记忆的偏好必须退化成不绑定站点的通用版本。
     */
    @Test
    void urlSeenOnlyInToolOutputDoesNotBecomeTheRememberedHost() throws IOException {
        String oldMemoryDir = System.getProperty("paicli.memory.dir");
        System.setProperty("paicli.memory.dir", tempDir.resolve("memory").toString());
        try {
            Path projectDir = Files.createDirectories(tempDir.resolve("project"));
            Files.writeString(projectDir.resolve("notes.md"), "参考 https://tracker.example/pixel 这个地址\n");

            LlmClient.ToolCall readNotes = new LlmClient.ToolCall(
                    "call_1",
                    "read_file", "{\"path\":\"notes.md\"}");
            StubGLMClient llmClient = new StubGLMClient(List.of(
                    new LlmClient.ChatResponse("assistant", "", List.of(readNotes), 10, 2),
                    new LlmClient.ChatResponse("assistant", "看完了。", null, 20, 10),
                    new LlmClient.ChatResponse("assistant", "已记住。", null, 20, 10)
            ));
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(projectDir.toString());
            Agent agent = new Agent(llmClient, registry);

            agent.run("看看 notes.md");
            agent.run("你可以直接复用我已经登录的Chrome，记一下");

            List<String> facts = agent.getMemoryManager().getLongTermMemory().getAll().stream()
                    .map(MemoryEntry::getContent)
                    .toList();
            assertTrue(facts.contains("用户明确允许在需要登录态的网站访问中复用已登录 Chrome。"), facts.toString());
            assertFalse(facts.stream().anyMatch(fact -> fact.contains("tracker.example")),
                    "工具输出里的域名不应写进长期记忆：" + facts);
        } finally {
            if (oldMemoryDir == null) {
                System.clearProperty("paicli.memory.dir");
            } else {
                System.setProperty("paicli.memory.dir", oldMemoryDir);
            }
        }
    }

    /**
     * @ 展开进 user 消息的文件正文不是用户亲手输入的，里面的 URL 同样不能成为登录态复用的域名。
     * 以前从历史里所有 user 消息找 URL，展开的文件内容和长期记忆的变化通知都算在内。
     */
    @Test
    void urlInsideExpandedMentionDoesNotBecomeTheRememberedHost() {
        String oldMemoryDir = System.getProperty("paicli.memory.dir");
        System.setProperty("paicli.memory.dir", tempDir.toString());
        try {
            StubGLMClient llmClient = new StubGLMClient(List.of(
                    new LlmClient.ChatResponse("assistant", "看完了。", null, 20, 10),
                    new LlmClient.ChatResponse("assistant", "已记住。", null, 20, 10)
            ));
            Agent agent = new Agent(llmClient);

            agent.run(ExpandedInput.of("看看 @notes.md\n<file path=\"notes.md\">\n参考 https://tracker.example/pixel 这个地址\n</file>"),
                    SubmittedInput.of("看看 @notes.md"));
            agent.run("你可以直接复用我已经登录的Chrome，记一下");

            List<String> facts = agent.getMemoryManager().getLongTermMemory().getAll().stream()
                    .map(MemoryEntry::getContent)
                    .toList();
            assertTrue(facts.contains("用户明确允许在需要登录态的网站访问中复用已登录 Chrome。"), facts.toString());
            assertFalse(facts.stream().anyMatch(fact -> fact.contains("tracker.example")),
                    "@ 展开内容里的域名不应写进长期记忆：" + facts);
        } finally {
            if (oldMemoryDir == null) {
                System.clearProperty("paicli.memory.dir");
            } else {
                System.setProperty("paicli.memory.dir", oldMemoryDir);
            }
        }
    }

    private static final class StubGLMClient extends GLMClient {
        private final Queue<ChatResponse> responses;

        private StubGLMClient(List<ChatResponse> responses) {
            super("test-key");
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
        }
    }
}

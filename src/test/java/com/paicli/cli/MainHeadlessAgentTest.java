package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClient;
import com.paicli.skill.Skill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainHeadlessAgentTest {

    private static final String ANSWER = "我是 yagent，一个面向代码库工作的智能编程 Agent。";

    /**
     * Runtime API 与后台任务只能拿到 run() 的返回值——没有终端可看。交互模式靠 renderer
     * 把答案打到屏幕上，所以流式输出后 run() 默认返回空串；无人值守入口必须显式要回最终答案。
     */
    @Test
    void headlessAgentReturnsFinalAnswerAfterStreaming(@TempDir Path tempDir) {
        String oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            Agent agent = ServeMode.createHeadlessAgent(new StreamingStubClient(ANSWER));

            assertEquals(ANSWER, agent.run("你是哪个模型？"));
        } finally {
            System.setProperty("user.home", oldHome);
        }
    }

    /** 对照组：默认（交互）行为保持不变，否则答案会在终端里打印两遍。 */
    @Test
    void interactiveAgentStillReturnsEmptyAfterStreaming() {
        Agent agent = new Agent(new StreamingStubClient(ANSWER));

        assertEquals("", agent.run("你是哪个模型？"));
    }

    @Test
    void headlessLoadsWorkflowBodyAndReferencesInTheSameRun(@TempDir Path tempDir) throws Exception {
        String oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.resolve("home").toString());
        try {
            Path workspace = Files.createDirectories(tempDir.resolve("workspace"));
            WorkflowClient client = new WorkflowClient();
            Agent agent = ServeMode.createHeadlessAgent(client, workspace);
            Skill skill = agent.getToolRegistry().getSkillRegistry().findSkill("openspec");
            assertNotNull(skill);
            assertEquals("workflow read", agent.run("读取 OpenSpec 的用法，说明怎么管理变更，不修改文件"));
            assertEquals(3, client.calls);
        } finally {
            System.setProperty("user.home", oldHome);
        }
    }

    private static final class WorkflowClient extends GLMClient {
        private int calls;

        private WorkflowClient() {
            super("test-key");
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            calls++;
            if (calls == 1) {
                assertTrue(messages.stream().anyMatch(m -> "system".equals(m.role())
                        && m.content().contains("**openspec**") && m.content().contains("**superpowers**")));
                return new ChatResponse("assistant", "", List.of(
                        new ToolCall("skill", "load_skill", "{\"name\":\"openspec\"}")), 20, 10);
            }
            if (calls == 2) {
                assertTrue(messages.stream().anyMatch(m -> "user".equals(m.role())
                        && m.content().contains("# OpenSpec for yagent")), "正文必须在本轮加载后立即注入");
                return new ChatResponse("assistant", "", List.of(new ToolCall("reference", "load_skill",
                        "{\"name\":\"openspec\",\"file\":\"references/openspec-propose.md\"}")), 20, 10);
            }
            assertTrue(messages.stream().anyMatch(m -> "tool".equals(m.role())
                    && m.content().contains("openspec instructions <artifact-id>")), "参考文件必须真的返回");
            return new ChatResponse("assistant", "workflow read", null, 20, 10);
        }
    }

    /** 先把答案流式吐给 listener，再作为最终响应返回——真实 provider 的行为。 */
    private static final class StreamingStubClient extends GLMClient {
        private final String answer;

        private StreamingStubClient(String answer) {
            super("test-key");
            this.answer = answer;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            listener.onContentDelta(answer);
            return new ChatResponse("assistant", answer, null, 20, 10);
        }
    }
}

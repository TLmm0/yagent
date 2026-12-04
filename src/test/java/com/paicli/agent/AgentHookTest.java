package com.paicli.agent;

import com.paicli.hook.HookRunner;
import com.paicli.hook.HookTestSupport;
import com.paicli.hook.HookTestSupport.HookSpec;
import com.paicli.llm.LlmClient;
import com.paicli.tool.ExpandedInput;
import com.paicli.tool.SubmittedInput;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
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
 * 主 Agent 和子 Agent 上的 hook：SessionStart / UserPromptSubmit / Stop / SubagentStop，
 * 以及工具前后 hook 的输出怎么进对话历史。模型换成按顺序回放的脚本。
 */
class AgentHookTest {

    @TempDir
    Path tempDir;

    private Path project;
    private String previousMemoryDir;
    private String previousStopMax;

    @BeforeEach
    void setUp() throws IOException {
        project = Files.createDirectories(tempDir.resolve("project"));
        previousMemoryDir = System.getProperty("paicli.memory.dir");
        System.setProperty("paicli.memory.dir", tempDir.resolve("memory").toString());
        previousStopMax = System.getProperty(HookRunner.STOP_MAX_PROPERTY);
    }

    @AfterEach
    void tearDown() {
        restore("paicli.memory.dir", previousMemoryDir);
        restore(HookRunner.STOP_MAX_PROPERTY, previousStopMax);
    }

    /** SessionStart 的输出进 system prompt，一段对话只跑一次，/clear 之后以 clear 为来源重跑。 */
    @Test
    void sessionStartContextGoesIntoSystemPromptOncePerConversation() throws Exception {
        Path log = project.resolve("session-start.log");
        String command = HookTestSupport.script(tempDir, "session-start.sh",
                "cat >> '" + log + "'; echo >> '" + log + "'; echo SESSION_RULE_MARKER");
        ScriptedClient client = new ScriptedClient(text("ok1"), text("ok2"), text("ok3"));
        Agent agent = agent(client, HookSpec.of("SessionStart", null, command));

        agent.run("first");
        agent.run("second");

        assertTrue(client.systemPrompt(0).contains("SESSION_RULE_MARKER"), client.systemPrompt(0));
        assertTrue(client.systemPrompt(0).contains("## Hook Context"));
        assertEquals(client.systemPrompt(0), client.systemPrompt(1), "一段对话内 system prompt 不变，提示词缓存才不失效");
        assertEquals(1, Files.readAllLines(log).stream().filter(line -> !line.isBlank()).count());

        agent.clearHistory();
        agent.run("third");

        List<String> runs = Files.readAllLines(log).stream().filter(line -> !line.isBlank()).toList();
        assertEquals(2, runs.size());
        assertTrue(runs.get(0).contains("\"source\":\"startup\""), runs.get(0));
        assertTrue(runs.get(1).contains("\"source\":\"clear\""), runs.get(1));
    }

    /** 被 UserPromptSubmit 拦下的输入不调模型、不进历史，原因返回给用户。 */
    @Test
    void userPromptSubmitBlockSkipsModelAndHistory() throws Exception {
        String command = HookTestSupport.script(tempDir, "guard.sh",
                "if grep -q forbidden; then echo 'no forbidden words' >&2; exit 2; fi");
        ScriptedClient client = new ScriptedClient(text("fine"));
        Agent agent = agent(client, HookSpec.of("UserPromptSubmit", null, command));

        String blocked = agent.run("this is forbidden");

        assertTrue(blocked.contains("UserPromptSubmit hook 拦下") && blocked.contains("no forbidden words"), blocked);
        assertEquals(0, client.calls(), "被拦下的输入不能发给模型");
        assertEquals(1, agent.getConversationHistory().size(), "历史里只剩 system");
        assertEquals(null, agent.lastFinalContent(), "plan 模式据此当成失败，不进审阅");

        agent.run("this is ok");
        assertEquals(1, client.calls());
    }

    /** UserPromptSubmit 补充的上下文单独一条 user 消息，放在用户输入前面。 */
    @Test
    void userPromptSubmitContextPrecedesTheInput() throws Exception {
        ScriptedClient client = new ScriptedClient(text("done"));
        Agent agent = agent(client, HookSpec.of("UserPromptSubmit", null,
                "echo '{\"hookSpecificOutput\":{\"hookEventName\":\"UserPromptSubmit\",\"additionalContext\":\"BRANCH_MARKER\"}}'"));

        agent.run("hello there");

        List<LlmClient.Message> sent = client.request(0);
        int contextIndex = indexOf(sent, "BRANCH_MARKER");
        int inputIndex = indexOf(sent, "hello there");
        assertTrue(contextIndex > 0 && contextIndex < inputIndex, "context=" + contextIndex + ", input=" + inputIndex);
        assertEquals("user", sent.get(contextIndex).role());
    }

    /** plan 模式批准执行那一轮发的是内部指令，不触发 UserPromptSubmit。 */
    @Test
    void planExecutionScopeDoesNotFireUserPromptSubmit() throws Exception {
        ScriptedClient client = new ScriptedClient(text("executed"));
        Agent agent = agent(client, HookSpec.of("UserPromptSubmit", null, "echo always blocked >&2; exit 2"));

        String executed = agent.run(ExpandedInput.of("按计划执行"), SubmittedInput.of("原始需求"),
                PlanModeRunner.EXECUTION_SCOPE);
        String planned = agent.run(ExpandedInput.of("原始需求"), SubmittedInput.of("原始需求"),
                PlanModeRunner.PLANNING_SCOPE);

        assertTrue(executed.contains("executed"), executed);
        assertTrue(planned.contains("UserPromptSubmit hook 拦下"), "规划那一轮是用户的输入，照常触发");
    }

    /** Stop hook 拦下后追加说明、继续循环；第二次放行后正常交付。 */
    @Test
    void stopHookMakesTheAgentContinueOnce() throws Exception {
        String command = HookTestSupport.script(tempDir, "stop.sh", counterScript(project.resolve("stop.count"),
                "echo 'run the tests first' >&2; exit 2"));
        ScriptedClient client = new ScriptedClient(text("draft answer"), text("final answer"));
        Agent agent = agent(client, HookSpec.of("Stop", null, command));

        String result = agent.run("do the task");

        assertTrue(result.contains("final answer"), result);
        assertEquals(2, client.calls());
        assertTrue(indexOf(client.request(1), "run the tests first") > 0, "第二次请求带上 Stop hook 的要求");
        assertEquals("2", Files.readString(project.resolve("stop.count")).strip());
    }

    /** 一直要求继续的 Stop hook 只能让模型继续到上限，之后照常结束。 */
    @Test
    void stopHookContinuationsAreCapped() throws Exception {
        System.setProperty(HookRunner.STOP_MAX_PROPERTY, "2");
        ScriptedClient client = new ScriptedClient(text("a1"), text("a2"), text("a3"), text("never used"));
        Agent agent = agent(client, HookSpec.of("Stop", null, "echo 'keep going' >&2; exit 2"));

        String result = agent.run("task");

        assertTrue(result.contains("a3"), result);
        assertEquals(3, client.calls(), "最初一次加两次继续");
    }

    /** 子 Agent 上的 SubagentStop 和主 Agent 的 Stop 对称。 */
    @Test
    void subagentStopIsSymmetricWithStop() throws Exception {
        String command = HookTestSupport.script(tempDir, "substop.sh", counterScript(project.resolve("sub.count"),
                "echo 'cite file paths in the summary' >&2; exit 2"));
        ScriptedClient client = new ScriptedClient(text("summary draft"), text("summary final"));
        ToolRegistry registry = registry(HookSpec.of("SubagentStop", null, command),
                HookSpec.of("Stop", null, "exit 2"));
        SubAgent explorer = new SubAgent("explorer", AgentRole.EXPLORER, client, registry);

        AgentMessage result = explorer.execute(AgentMessage.task("main", "look around"), silentOut());

        assertTrue(result.content().contains("summary final"), result.content());
        assertEquals(2, client.calls());
        assertTrue(indexOf(client.request(1), "cite file paths in the summary") > 0);
    }

    /** 工具前后 hook 的输出拼在工具结果后面，发给模型。 */
    @Test
    void toolHookNoteReachesTheModel() throws Exception {
        Files.writeString(project.resolve("notes.txt"), "hello");
        ScriptedClient client = new ScriptedClient(
                toolCall("call-1", "read_file", "{\"path\":\"notes.txt\"}"),
                text("done"));
        Agent agent = agent(client, HookSpec.of("PostToolUse", "read_file",
                "echo '{\"additionalContext\":\"POST_HOOK_NOTE\"}'"));

        agent.run("read the notes");

        List<LlmClient.Message> second = client.request(1);
        int noteIndex = indexOf(second, "POST_HOOK_NOTE");
        assertTrue(noteIndex > 0);
        assertEquals("tool", second.get(noteIndex).role());
    }

    // ---------------------------------------------------------------- helpers

    private Agent agent(ScriptedClient client, HookSpec... specs) throws IOException {
        return new Agent(client, registry(specs));
    }

    private ToolRegistry registry(HookSpec... specs) throws IOException {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        registry.setHooks(HookTestSupport.runner(project, specs));
        return registry;
    }

    /** 第一次调用执行 onFirst，之后放行；调用次数写进 counter 文件。 */
    private static String counterScript(Path counter, String onFirst) {
        return "f='" + counter + "'; n=$(cat \"$f\" 2>/dev/null || echo 0); n=$((n+1)); echo $n > \"$f\"; "
                + "if [ \"$n\" -eq 1 ]; then " + onFirst + "; fi";
    }

    private static LlmClient.ChatResponse text(String content) {
        return new LlmClient.ChatResponse("assistant", content, null, 100, 10);
    }

    private static LlmClient.ChatResponse toolCall(String id, String name, String args) {
        return new LlmClient.ChatResponse("assistant", "", List.of(new LlmClient.ToolCall(id, name, args)), 100, 10);
    }

    private static int indexOf(List<LlmClient.Message> messages, String needle) {
        for (int i = 0; i < messages.size(); i++) {
            String content = messages.get(i).content();
            if (content != null && content.contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    private static PrintStream silentOut() {
        return new PrintStream(OutputStream.nullOutputStream());
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    private static final class ScriptedClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Message>> requests = new ArrayList<>();

        private ScriptedClient(ChatResponse... responses) {
            this.responses = new ArrayDeque<>(List.of(responses));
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

        @Override
        public int maxContextWindow() {
            return 256_000;
        }

        int calls() {
            return requests.size();
        }

        List<Message> request(int index) {
            return requests.get(index);
        }

        String systemPrompt(int index) {
            return requests.get(index).get(0).content();
        }
    }
}

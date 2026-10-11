package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.memory.LongTermMemory;
import com.paicli.memory.MemoryManager;
import com.paicli.plan.ExecutionPlan;
import com.paicli.plan.Planner;
import com.paicli.plan.Task;
import com.paicli.skill.SkillContextBuffer;
import com.paicli.skill.SkillRegistry;
import com.paicli.skill.SkillStateStore;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * load_skill 加载的正文要在同一次 run 的下一次调模型时就送到模型面前。
 *
 * <p>改动之前正文只在「构造下一条用户输入」时才被取出：模型照 skill 描述先调 load_skill，
 * 拿到的只有一句「已加载」，本次任务全程看不到说明书。原有测试只验证了「调用后缓冲区里有内容」，
 * 没验证内容有没有真的进对话，所以这个缺口一直没暴露。</p>
 *
 * <p>判断依据用正文里独有的标记而不是「## 已加载 Skill：」标题：load_skill 的工具结果
 * 本身就提到这个标题，只看标题会把「只拿到一句确认」误判成「拿到了正文」。</p>
 */
class SkillMidRunInjectionTest {

    private static final String SKILL_NAME = "demo-skill";
    private static final String BODY_MARKER = "SKILL-BODY-MARKER：先列清单再动手";

    @TempDir
    Path tempDir;

    private SkillRegistry skills;
    private SkillContextBuffer buffer;
    private ToolRegistry registry;

    @BeforeEach
    void setUp() throws IOException {
        Path skillDir = tempDir.resolve("user-skills").resolve(SKILL_NAME);
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"),
                "---\nname: " + SKILL_NAME
                        + "\ndescription: 整理类任务的做法\n---\n# 做法\n" + BODY_MARKER + "\n");
        skills = new SkillRegistry(null, tempDir.resolve("user-skills"), null,
                new SkillStateStore(tempDir.resolve("skills.json")));
        skills.reload();

        buffer = new SkillContextBuffer();
        registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        registry.setSkillRegistry(skills);
        registry.setSkillContextBuffer(buffer);
    }

    @Test
    void reactRunSeesSkillBodyBeforeItsNextModelCall() {
        RecordingClient llm = new RecordingClient(List.of(loadSkillCall(), answer("清单如下：甲、乙、丙。")));
        Agent agent = new Agent(llm, registry);
        agent.setSkillRegistry(skills);
        agent.setSkillContextBuffer(buffer);

        agent.run("请按 demo-skill 的做法整理一下项目说明");

        assertEquals(2, llm.requests.size());
        assertEquals(0, countBodyInUserMessages(llm.requests.get(0)));
        assertEquals(1, countBodyInUserMessages(llm.requests.get(1)),
                "load_skill 之后的那次调模型就应该带上正文，而不是等用户下一条输入");
        assertInjectedAfterToolResult(llm.requests.get(1));
        assertTrue(buffer.isEmpty(), "注入后缓冲区应被消费掉");
    }

    /** 一次性消费：循环里已经注入过的正文，不能在下一条用户输入前面再拼一遍。 */
    @Test
    void injectedSkillIsNotRepeatedOnNextUserTurn() {
        RecordingClient llm = new RecordingClient(List.of(
                loadSkillCall(), answer("清单如下：甲、乙、丙。"), answer("好的，乙排在最前。")));
        Agent agent = new Agent(llm, registry);
        agent.setSkillRegistry(skills);
        agent.setSkillContextBuffer(buffer);

        agent.run("请按 demo-skill 的做法整理一下项目说明");
        agent.run("请把乙放到最前面");

        assertEquals(3, llm.requests.size());
        assertEquals(1, countBodyInUserMessages(llm.requests.get(2)),
                "正文只应在历史里出现一次");
    }

    @Test
    void planTaskSeesSkillBodyBeforeItsNextModelCall() {
        RecordingClient llm = new RecordingClient(List.of(loadSkillCall(), answer("清单如下：甲、乙、丙。")));
        PrintStream out = silentOut();
        MemoryManager memoryManager = new MemoryManager(
                llm, 4096, 128000, new LongTermMemory(tempDir.resolve("memory-store").toFile()));
        PlanExecuteAgent agent = new PlanExecuteAgent(
                llm,
                registry,
                new SingleTaskPlanner(llm, out),
                memoryManager,
                (goal, plan) -> PlanExecuteAgent.PlanReviewDecision.execute(),
                out);
        agent.setSkillRegistry(skills);
        agent.setSkillContextBuffer(buffer);

        agent.run("请按 demo-skill 的做法整理一下项目说明");

        assertEquals(2, llm.requests.size());
        assertEquals(0, countBodyInUserMessages(llm.requests.get(0)));
        assertEquals(1, countBodyInUserMessages(llm.requests.get(1)),
                "同一个计划任务里就该看到正文，而不是等到下一个任务");
        assertInjectedAfterToolResult(llm.requests.get(1));
        assertTrue(buffer.isEmpty());
    }

    /** 生产里的只读探索子 Agent 没有 load_skill；这里不设白名单，验证循环本身与另外两条路径对称。 */
    @Test
    void subAgentSeesSkillBodyBeforeItsNextModelCall() {
        RecordingClient llm = new RecordingClient(List.of(loadSkillCall(), answer("清单如下：甲、乙、丙。")));
        SubAgent subAgent = new SubAgent("test-sub", AgentRole.EXPLORER, llm, registry);
        subAgent.setSkillRegistry(skills);
        subAgent.setSkillContextBuffer(buffer);

        subAgent.execute(AgentMessage.task("main", "按 demo-skill 的做法整理一下项目说明"), silentOut());

        assertEquals(2, llm.requests.size());
        assertEquals(0, countBodyInUserMessages(llm.requests.get(0)));
        assertEquals(1, countBodyInUserMessages(llm.requests.get(1)));
        assertInjectedAfterToolResult(llm.requests.get(1));
        assertTrue(buffer.isEmpty());
    }

    private static long countBodyInUserMessages(List<LlmClient.Message> request) {
        return request.stream()
                .filter(message -> "user".equals(message.role()))
                .map(LlmClient.Message::content)
                .filter(content -> content != null && content.contains(BODY_MARKER))
                .count();
    }

    /** 注入的消息必须排在 load_skill 的工具结果之后：先有调用，才有正文。 */
    private static void assertInjectedAfterToolResult(List<LlmClient.Message> request) {
        int toolResult = -1;
        int injected = -1;
        for (int i = 0; i < request.size(); i++) {
            LlmClient.Message message = request.get(i);
            String content = message.content() == null ? "" : message.content();
            if ("tool".equals(message.role()) && content.contains("已加载 skill '" + SKILL_NAME + "'")) {
                toolResult = i;
            }
            if ("user".equals(message.role()) && content.contains(BODY_MARKER)) {
                injected = i;
            }
        }
        assertTrue(toolResult >= 0, "应当有 load_skill 的工具结果");
        assertTrue(injected > toolResult, "正文应紧跟在工具结果之后注入");
    }

    private static LlmClient.ChatResponse loadSkillCall() {
        LlmClient.ToolCall call = new LlmClient.ToolCall(
                "call_skill", "load_skill", "{\"name\":\"" + SKILL_NAME + "\"}");
        return new LlmClient.ChatResponse("assistant", "", List.of(call), 10, 2);
    }

    private static LlmClient.ChatResponse answer(String content) {
        return new LlmClient.ChatResponse("assistant", content, null, 10, 2);
    }

    private static PrintStream silentOut() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }

    private static final class SingleTaskPlanner extends Planner {
        private SingleTaskPlanner(LlmClient llmClient, PrintStream out) {
            super(llmClient, out);
        }

        @Override
        public ExecutionPlan createPlan(String goal) {
            ExecutionPlan plan = new ExecutionPlan("plan-skill", goal);
            plan.addTask(new Task("task_1", "按 skill 做法整理项目说明", Task.TaskType.ANALYSIS));
            plan.computeExecutionOrder();
            return plan;
        }
    }

    private static final class RecordingClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Message>> requests = new ArrayList<>();

        private RecordingClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            requests.add(List.copyOf(messages));
            ChatResponse next = responses.poll();
            if (next == null) {
                throw new IllegalStateException("预期之外的第 " + requests.size() + " 次 LLM 调用");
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

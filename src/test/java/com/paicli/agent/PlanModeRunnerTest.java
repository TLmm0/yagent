package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.prompt.PromptMode;
import com.paicli.prompt.PromptRepository;
import com.paicli.runtime.CancellationContext;
import com.paicli.runtime.CancellationToken;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /plan 的两个阶段跑在同一个 Agent 上：规划阶段只能调只读工具，批准后执行阶段不限。
 *
 * <p>以前的 Plan-and-Execute 规划时不带任何工具，计划是没看代码就定的；这组测试守的是
 * 「规划时看得到代码、但动不了代码」这条边界，以及审阅的三种结果各自走到哪里。
 * 只读是在调用时拒绝的，两个阶段发给模型的工具列表一字不差，免得打掉提示词缓存。</p>
 */
class PlanModeRunnerTest {

    private static final String INSTRUCTION = "只读规划说明";

    @TempDir
    Path tempDir;

    /**
     * 工具定义排在提示词前缀最前面。规划阶段要是换一套工具列表，进入规划时整段历史按原价重算，
     * 批准执行换回来时规划那几轮又算一遍；所以普通对话、规划、执行三段发出去的工具定义必须一字不差。
     */
    @Test
    void toolListStaysIdenticalAcrossPhasesSoPromptCacheSurvives() {
        RecordingClient llm = new RecordingClient(List.of(
                answer("README 第一段讲的是安装步骤。"),
                answer("计划：只改 README 第一段。"),
                answer("执行完毕，详见上文。")));
        Agent agent = new Agent(llm, registry());

        agent.run("README 第一段讲的是什么？");
        new PlanModeRunner(agent, (goal, plan) -> PlanModeRunner.ReviewDecision.execute(), silentOut(), INSTRUCTION)
                .run("把 README 第一段改短");

        assertEquals(3, llm.tools.size());
        assertTrue(llm.toolNames.get(1).contains("read_file"), "规划阶段要能读代码，否则又回到不看代码就定计划");
        assertTrue(llm.toolNames.get(1).contains("write_file"), "规划阶段也照发完整工具列表，只在调用时拒绝");
        assertEquals(llm.tools.get(0), llm.tools.get(1), "进入规划阶段时工具定义不能变");
        assertEquals(llm.tools.get(1), llm.tools.get(2), "批准执行时工具定义不能变");
    }

    /** 规划阶段看得到写工具但调不了：调用在执行前就被拒，拒绝原因说清是规划阶段、只读命令也不行。 */
    @Test
    void writeCallDuringPlanningIsDeniedAndNothingIsWritten() {
        RecordingClient llm = new RecordingClient(List.of(
                calls(write("call_write", "evil.txt"),
                        new LlmClient.ToolCall("call_ls", "execute_command", "{\"command\":\"ls\"}")),
                answer("计划：先确认 evil.txt 是否需要创建。")));

        String result = runner(llm, (goal, plan) -> PlanModeRunner.ReviewDecision.cancel()).run("建一个 evil.txt");

        assertEquals(PlanModeRunner.CANCELED_MESSAGE, result);
        assertFalse(Files.exists(tempDir.resolve("evil.txt")), "规划阶段不能写出文件");
        List<String> denials = toolResults(llm, 1);
        assertEquals(2, denials.size());
        assertTrue(denials.stream().allMatch(text -> text.contains("TOOL_OUT_OF_SCOPE")),
                "写文件和执行命令（哪怕只是 ls）在规划阶段都要拒，实际是 " + denials);
        assertTrue(denials.get(0).contains(PlanModeRunner.OUT_OF_SCOPE_REASON),
                "拒绝原因要原样回给模型，它才知道这是规划阶段的限制、不该原样重试");
    }

    @Test
    void cancelAtReviewSkipsExecution() {
        RecordingClient llm = new RecordingClient(List.of(answer("计划：只改 README。")));

        String result = runner(llm, (goal, plan) -> PlanModeRunner.ReviewDecision.cancel()).run("把 README 改短");

        assertEquals(PlanModeRunner.CANCELED_MESSAGE, result);
        assertEquals(1, llm.messages.size(), "取消后不该再调模型");
    }

    @Test
    void supplementReplansReadOnlyThenExecutes() {
        RecordingClient llm = new RecordingClient(List.of(
                answer("计划 A：只改 README。"),
                calls(write("call_replan", "replan.txt")),
                answer("计划 B：改 README，并补一个测试。"),
                calls(write("call_exec", "done.txt")),
                answer("执行完毕，详见上文。")));
        List<String> reviewedPlans = new ArrayList<>();
        PlanModeRunner.ReviewHandler handler = (goal, plan) -> {
            reviewedPlans.add(plan);
            return reviewedPlans.size() == 1
                    ? PlanModeRunner.ReviewDecision.supplement("还要补测试")
                    : PlanModeRunner.ReviewDecision.execute();
        };

        runner(llm, handler).run("把 README 改短");

        assertEquals(List.of("计划 A：只改 README。", "计划 B：改 README，并补一个测试。"), reviewedPlans,
                "审阅拿到的应该是每次规划交付的计划全文");
        assertEquals(5, llm.messages.size());
        assertTrue(lastUserMessage(llm, 1).contains("还要补测试"));
        assertFalse(Files.exists(tempDir.resolve("replan.txt")), "重新规划仍然只读");
        assertTrue(Files.exists(tempDir.resolve("done.txt")), "批准之后才能写");
    }

    /** 计划和执行在同一段对话里：执行时看得到计划，执行完继续追问也接得上。 */
    @Test
    void executionSeesThePlanInTheSameConversation() {
        RecordingClient llm = new RecordingClient(List.of(
                answer("计划：只改 README 第一段。"), answer("执行完毕，详见上文。")));

        runner(llm, (goal, plan) -> PlanModeRunner.ReviewDecision.execute()).run("把 README 第一段改短");

        assertTrue(llm.messages.get(1).stream().anyMatch(message -> "assistant".equals(message.role())
                && "计划：只改 README 第一段。".equals(message.content())));
        assertTrue(lastUserMessage(llm, 1).contains("用户已批准上面的计划"));
    }

    @Test
    void cancelledPlanningNeverReachesReview() {
        CancellationToken token = CancellationContext.startRun();
        try {
            RecordingClient llm = new RecordingClient(List.of(answer("计划：只改 README。")));
            llm.onChat = token::cancel;
            boolean[] reviewed = {false};

            String result = runner(llm, (goal, plan) -> {
                reviewed[0] = true;
                return PlanModeRunner.ReviewDecision.execute();
            }).run("把 README 改短");

            assertFalse(reviewed[0], "规划被取消时不该弹审阅");
            assertTrue(result.contains("已取消"));
            assertEquals(1, llm.messages.size());
        } finally {
            CancellationContext.clear(token);
        }
    }

    /**
     * 用户敲了 /plan 就是明确要求调查。任务写得像个话题、不像命令时，
     * 规划阶段也必须拿得到只读工具（工具策略不按原文猜意图）。
     */
    @Test
    void topicLikeTaskStillGetsReadOnlyToolsWhilePlanning() {
        String topic = "Agent 的停滞检测";
        RecordingClient llm = new RecordingClient(List.of(answer("计划：先读 AgentBudget。")));
        runner(llm, (goal, plan) -> PlanModeRunner.ReviewDecision.cancel()).run(topic);

        assertTrue(llm.toolNames.get(0).contains("read_file"));
    }

    /** 规划阶段在提问时没有计划可批：不弹审阅，记下状态等用户回答。 */
    @Test
    void clarificationSkipsReviewAndWaitsForAnswer() {
        RecordingClient llm = new RecordingClient(List.of(
                answer("要改的是 CLI 的输出，还是 Runtime API 的返回？两种改法完全不同。\n\n【待确认】")));
        boolean[] reviewed = {false};
        PlanModeRunner runner = runner(llm, (goal, plan) -> {
            reviewed[0] = true;
            return PlanModeRunner.ReviewDecision.execute();
        });

        String result = runner.run("把错误提示改友好一点");

        assertFalse(reviewed[0], "模型在提问，没有计划可批，不该弹审阅");
        assertEquals(PlanModeRunner.AWAITING_ANSWER_MESSAGE, result);
        assertEquals(1, llm.messages.size(), "提问之后不该自己接着执行");
        PlanModeRunner.PendingClarification pending = runner.pendingClarification();
        assertNotNull(pending);
        assertEquals("把错误提示改友好一点", pending.goal());
    }

    /** 用户回答后接着只读规划，交出计划才进审阅，批准后才拿到写工具。 */
    @Test
    void answerResumesReadOnlyPlanningThenReviewsAndExecutes() {
        RecordingClient llm = new RecordingClient(List.of(
                answer("改 CLI 的输出还是 Runtime API 的返回？\n【待确认】"),
                calls(write("call_early", "early.txt")),
                answer("计划：只改 CLI 的错误输出。"),
                calls(write("call_exec", "cli.txt")),
                answer("执行完毕，详见上文。")));
        List<String> reviewed = new ArrayList<>();
        PlanModeRunner runner = runner(llm, (goal, plan) -> {
            reviewed.add(goal + " | " + plan);
            return PlanModeRunner.ReviewDecision.execute();
        });

        runner.run("把错误提示改友好一点");
        runner.resume(runner.pendingClarification(), "只改 CLI");

        assertEquals(List.of("把错误提示改友好一点 | 计划：只改 CLI 的错误输出。"), reviewed,
                "审阅只看到真正的计划，目标仍是原任务");
        assertEquals(5, llm.messages.size());
        assertTrue(lastUserMessage(llm, 1).contains("只改 CLI"));
        assertTrue(llm.messages.get(1).stream().anyMatch(message -> "assistant".equals(message.role())
                        && message.content() != null && message.content().contains("【待确认】")),
                "接着规划时模型要看得到自己问过什么");
        assertFalse(Files.exists(tempDir.resolve("early.txt")), "回答之后的规划仍然只读");
        assertTrue(Files.exists(tempDir.resolve("cli.txt")), "批准之后才能写");
        assertNull(runner.pendingClarification());
    }

    /** 回答是用户亲手敲的：里面给的 URL 接着规划时可以访问，和补充要求一样。 */
    @Test
    void urlGivenInAnswerIsTrustedWhileReplanning() {
        LlmClient.ToolCall fetch = new LlmClient.ToolCall(
                "call_fetch", "web_fetch", "{\"url\":\"http://localhost/spec\"}");
        RecordingClient llm = new RecordingClient(List.of(
                answer("按哪份接口文档改？\n【待确认】"),
                new LlmClient.ChatResponse("assistant", "", List.of(fetch), 10, 2),
                answer("计划：按文档改返回格式。")));
        PlanModeRunner runner = runner(llm, (goal, plan) -> PlanModeRunner.ReviewDecision.cancel());

        runner.run("按接口文档改返回格式");
        runner.resume(runner.pendingClarification(), "按 http://localhost/spec 这份");

        List<String> toolResults = llm.messages.get(2).stream()
                .filter(message -> "tool".equals(message.role()))
                .map(message -> message.content() == null ? "" : message.content())
                .toList();
        assertEquals(1, toolResults.size());
        assertFalse(toolResults.get(0).contains("UNGROUNDED_URL"),
                "回答里的 URL 应该算用户给的来源，实际是：" + toolResults.get(0));
    }

    @Test
    void clarificationMarkerMustBeTheLastLine() {
        assertTrue(PlanModeRunner.needsClarification("问题一？\n【待确认】"));
        assertTrue(PlanModeRunner.needsClarification("问题一？\n\n**【待确认】**\n"));
        assertTrue(PlanModeRunner.needsClarification("问题一？\n`【待确认】`"));
        assertTrue(PlanModeRunner.needsClarification("问题一？\n[待确认]"));
        assertTrue(PlanModeRunner.needsClarification("问题一？\n【待确认】。"));

        assertFalse(PlanModeRunner.needsClarification("计划：先改 A。\n待确认：B 要不要一起改，默认不改。"),
                "计划里写「待确认」事项是正常的，不能当成提问");
        assertFalse(PlanModeRunner.needsClarification("【待确认】\n计划：先改 A，再改 B。"),
                "标记不在最后一行就按计划处理，照常弹审阅");
        assertFalse(PlanModeRunner.needsClarification(""));
        assertFalse(PlanModeRunner.needsClarification(null));
    }

    /** 标记写在规划说明里，代码按同一个字符串判断：只改一边，提问就会被当成计划。 */
    @Test
    void planningPromptUsesTheSameMarker() {
        String prompt = PromptRepository.createDefault().loadRequired(PromptMode.PLAN.resourcePath());
        assertTrue(prompt.contains(PlanModeRunner.CLARIFICATION_MARKER));
    }

    private PlanModeRunner runner(RecordingClient llm, PlanModeRunner.ReviewHandler handler) {
        return new PlanModeRunner(new Agent(llm, registry()), handler, silentOut(), INSTRUCTION);
    }

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        return registry;
    }

    private static String lastUserMessage(RecordingClient llm, int requestIndex) {
        List<LlmClient.Message> request = llm.messages.get(requestIndex);
        for (int i = request.size() - 1; i >= 0; i--) {
            if ("user".equals(request.get(i).role())) {
                return request.get(i).content() == null ? "" : request.get(i).content();
            }
        }
        return "";
    }

    /** 第 requestIndex 次请求里所有工具结果的正文。 */
    private static List<String> toolResults(RecordingClient llm, int requestIndex) {
        return llm.messages.get(requestIndex).stream()
                .filter(message -> "tool".equals(message.role()))
                .map(message -> message.content() == null ? "" : message.content())
                .toList();
    }

    private static LlmClient.ChatResponse answer(String content) {
        return new LlmClient.ChatResponse("assistant", content, null, 10, 2);
    }

    private static LlmClient.ChatResponse calls(LlmClient.ToolCall... toolCalls) {
        return new LlmClient.ChatResponse("assistant", "", List.of(toolCalls), 10, 2);
    }

    private static LlmClient.ToolCall write(String id, String path) {
        return new LlmClient.ToolCall(id, "write_file", "{\"path\":\"" + path + "\",\"content\":\"x\"}");
    }

    private static PrintStream silentOut() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }

    private static final class RecordingClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Message>> messages = new ArrayList<>();
        private final List<List<String>> toolNames = new ArrayList<>();
        private final List<List<Tool>> tools = new ArrayList<>();
        private Runnable onChat = () -> { };

        private RecordingClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            this.messages.add(List.copyOf(messages));
            toolNames.add(tools == null ? List.of() : tools.stream().map(Tool::name).toList());
            this.tools.add(tools == null ? List.of() : List.copyOf(tools));
            onChat.run();
            ChatResponse next = responses.poll();
            if (next == null) {
                throw new IllegalStateException("预期之外的第 " + this.messages.size() + " 次 LLM 调用");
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

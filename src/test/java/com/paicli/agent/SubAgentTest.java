package com.paicli.agent;

import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClient;
import com.paicli.runtime.CancellationContext;
import com.paicli.runtime.CancellationToken;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubAgentTest {

    /**
     * explorer 需要产生动作（只读探索也要调工具），所以启用工具。
     */
    @Test
    void shouldEnableToolsForExplorerRole() throws Exception {
        assertTrue(invokeShouldUseTools(new SubAgent("explorer", AgentRole.EXPLORER,
                new GLMClient("test-key"), new ToolRegistry())));
    }

    /**
     * 用户取消后，子 Agent 必须在进入下一轮前退出，不能一路跑到硬轮数上限。
     *
     * <p>回归用例：子 Agent 曾经完全不查 {@code CancellationContext}（主 Agent 查 2 处、
     * 它查 0 处），Ctrl+C 之后卡在探索循环里的任务要跑满 12 轮才停。</p>
     */
    @Test
    void shouldStopImmediatelyWhenCancelledBeforeIteration() {
        CancellationToken token = CancellationContext.startRun();
        try {
            token.cancel();
            SubAgent explorer = new SubAgent("test-explorer", AgentRole.EXPLORER,
                    new NeverCalledClient(), new ToolRegistry());

            AgentMessage result = explorer.execute(
                    AgentMessage.task("main", "查一件事"), silentOut());

            assertTrue(result.content().contains("已取消"), result.content());
        } finally {
            CancellationContext.clear(token);
        }
    }

    /** 取消后 LLM 一次都不该被调用——被调到就说明取消检查在循环里的位置不对。 */
    private static final class NeverCalledClient extends GLMClient {
        private NeverCalledClient() {
            super("test-key");
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) {
            throw new AssertionError("已取消后不应再调用 LLM");
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            throw new AssertionError("已取消后不应再调用 LLM");
        }
    }

    private static PrintStream silentOut() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }

    /**
     * 迟到的推理内容归入补充区，不打乱正文。
     */
    @Test
    void shouldRouteLateReasoningToSupplementalSection() {
        // 模拟服务器先下发 content、再追加 reasoning 的情况
        ScriptedStreamClient llm = new ScriptedStreamClient(listener -> {
            listener.onContentDelta("最终答案内容");
            listener.onReasoningDelta("这段思考在答案之后才到");
        });
        SubAgent explorer = new SubAgent("test-explorer", AgentRole.EXPLORER, llm, new ToolRegistry());

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(baos, true, StandardCharsets.UTF_8);
        explorer.execute(AgentMessage.task("orchestrator", "随便任务"), ps);
        ps.flush();

        String output = baos.toString(StandardCharsets.UTF_8);
        int contentHeadingIdx = output.indexOf("探索输出");
        int contentBodyIdx = output.indexOf("最终答案内容");
        int supplementalHeadingIdx = output.indexOf("补充思考");
        int lateReasoningIdx = output.indexOf("这段思考在答案之后才到");

        assertTrue(contentHeadingIdx >= 0, "探索输出 heading should appear: " + output);
        assertTrue(contentBodyIdx > contentHeadingIdx, "content body should be under 探索输出");
        assertTrue(supplementalHeadingIdx > contentBodyIdx,
                "late reasoning must appear under 补充思考 heading AFTER content, not mixed in");
        assertTrue(lateReasoningIdx > supplementalHeadingIdx,
                "late reasoning body should follow 补充思考 heading");
    }

    /**
     * 跨工具轮次时重新打印标题。
     */
    @Test
    void shouldPrintFreshHeadingsAcrossToolIterations() {
        // 两轮迭代：第一轮 content + tool_call（narration），第二轮纯 content（final answer）
        // resetBetweenIterations 被调用后，第二轮应该重新打印「探索思考」和「探索输出」标题
        MultiCallStreamClient llm = new MultiCallStreamClient(List.of(
                // 迭代 1：reasoning + content narration + tool_call
                new CallScript(
                        listener -> {
                            listener.onReasoningDelta("准备调用工具……");
                            listener.onContentDelta("我来调用 list_dir 工具");
                        },
                        new LlmClient.ChatResponse(
                                "assistant",
                                "我来调用 list_dir 工具",
                                "准备调用工具……",
                                List.of(new LlmClient.ToolCall(
                                        "call_1",
                                        new LlmClient.ToolCall.Function("list_dir", "{\"path\":\".\"}")
                                )),
                                10, 5
                        )
                ),
                // 迭代 2：reasoning + content（最终答案），无 tool_call
                new CallScript(
                        listener -> {
                            listener.onReasoningDelta("分析完成");
                            listener.onContentDelta("目录列出完毕");
                        },
                        new LlmClient.ChatResponse(
                                "assistant",
                                "目录列出完毕",
                                "分析完成",
                                null,
                                8, 3
                        )
                )
        ));
        SubAgent explorer = new SubAgent("e1", AgentRole.EXPLORER, llm, new ToolRegistry());

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(baos, true, StandardCharsets.UTF_8);
        explorer.execute(AgentMessage.task("orchestrator", "任务"), ps);
        ps.flush();

        String output = baos.toString(StandardCharsets.UTF_8);
        // 两轮各自打印一次「探索思考」
        int firstReasoning = output.indexOf("探索思考");
        int secondReasoning = firstReasoning < 0 ? -1 : output.indexOf("探索思考", firstReasoning + 1);
        assertTrue(firstReasoning >= 0, "第一轮应打印探索思考标题");
        assertTrue(secondReasoning > firstReasoning,
                "工具执行后第二轮应重新打印探索思考标题，实际输出：\n" + output);

        // 「探索输出」同样出现两次
        int firstContent = output.indexOf("探索输出");
        int secondContent = firstContent < 0 ? -1 : output.indexOf("探索输出", firstContent + 1);
        assertTrue(firstContent >= 0, "第一轮应打印探索输出标题");
        assertTrue(secondContent > firstContent,
                "工具执行后第二轮应重新打印探索输出标题，实际输出：\n" + output);
    }

    /**
     * 纯空白的推理增量不产生空标题。
     */
    @Test
    void shouldNotEmitEmptyReasoningHeadingForWhitespaceDeltas() {
        // 仅下发空白 reasoning 然后下发 content —— 不能产生空的"探索思考"标题
        ScriptedStreamClient llm = new ScriptedStreamClient(listener -> {
            listener.onReasoningDelta("  ");
            listener.onReasoningDelta("\n");
            listener.onContentDelta("答案");
        });
        SubAgent explorer = new SubAgent("test-explorer", AgentRole.EXPLORER, llm, new ToolRegistry());

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(baos, true, StandardCharsets.UTF_8);
        explorer.execute(AgentMessage.task("orchestrator", "随便任务"), ps);
        ps.flush();

        String output = baos.toString(StandardCharsets.UTF_8);
        assertFalse(output.contains("探索思考"),
                "whitespace-only reasoning should not produce an empty reasoning heading: " + output);
        assertTrue(output.contains("探索输出"), "content heading should still appear");
        assertTrue(output.contains("答案"), "content should still appear");
    }

    /**
     * 显式轮数上限触发时返回部分结果，并在收尾调用中禁用工具。
     * 收尾只让模型总结，不能再发起新的工具调用。
     */
    @Test
    void explicitIterationLimitReturnsPartialResultWithToolsDisabled() {
        String old = System.getProperty("paicli.react.hard.max.iterations");
        try {
            System.setProperty("paicli.react.hard.max.iterations", "1");
            BudgetFinalizationClient llm = new BudgetFinalizationClient(List.of(
                    new LlmClient.ChatResponse(
                            "assistant",
                            "",
                            List.of(new LlmClient.ToolCall(
                                    "call_1",
                                    new LlmClient.ToolCall.Function("list_dir", "{\"path\":\".\"}"))),
                            10,
                            2),
                    new LlmClient.ChatResponse(
                            "assistant", "目录已读取，但尚未完成进一步分析。", null, 10, 2)));
            SubAgent explorer = new SubAgent("worker", AgentRole.EXPLORER, llm, new ToolRegistry());

            AgentMessage result = explorer.execute(
                    AgentMessage.task("orchestrator", "列出当前目录并分析"),
                    new PrintStream(new ByteArrayOutputStream()));

            assertEquals(AgentMessage.Type.RESULT, result.type());
            assertTrue(result.content().contains("部分完成"));
            assertEquals(2, llm.toolSnapshots.size());
            assertTrue(llm.toolSnapshots.get(1).isEmpty(), "SubAgent 收尾调用不得暴露工具");
        } finally {
            if (old == null) {
                System.clearProperty("paicli.react.hard.max.iterations");
            } else {
                System.setProperty("paicli.react.hard.max.iterations", old);
            }
        }
    }

    private boolean invokeShouldUseTools(SubAgent agent) throws Exception {
        Method method = SubAgent.class.getDeclaredMethod("shouldUseTools");
        method.setAccessible(true);
        return (boolean) method.invoke(agent);
    }

    /**
     * 可编排 delta 下发顺序的 stub GLM 客户端，用于测试流式渲染在异常顺序下的行为。
     */
    private static final class ScriptedStreamClient extends GLMClient {
        private final Consumer<StreamListener> script;

        private ScriptedStreamClient(Consumer<StreamListener> script) {
            super("test-key");
            this.script = script;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            script.accept(listener);
            // 返回空 toolCalls 让 SubAgent 作为最终结果返回
            return new ChatResponse("assistant", "最终答案内容", "这段思考在答案之后才到", null, 10, 5);
        }
    }

    /**
     * 多轮次脚本：每次 chat() 调用按顺序消费一条 CallScript，支持测试 tool-call 分支的后续迭代。
     */
    private record CallScript(Consumer<LlmClient.StreamListener> streamScript, LlmClient.ChatResponse response) {}

    private static final class MultiCallStreamClient extends GLMClient {
        private final java.util.Iterator<CallScript> iter;

        private MultiCallStreamClient(List<CallScript> scripts) {
            super("test-key");
            this.iter = scripts.iterator();
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            if (!iter.hasNext()) {
                throw new IOException("脚本已耗尽，未预设第 N 次调用");
            }
            CallScript next = iter.next();
            next.streamScript().accept(listener);
            return next.response();
        }
    }

    private static final class BudgetFinalizationClient extends GLMClient {
        private final java.util.Queue<ChatResponse> responses;
        private final java.util.List<java.util.List<Tool>> toolSnapshots = new java.util.ArrayList<>();

        private BudgetFinalizationClient(List<ChatResponse> responses) {
            super("test-key");
            this.responses = new java.util.ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            toolSnapshots.add(tools == null ? List.of() : List.copyOf(tools));
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
        }
    }
}

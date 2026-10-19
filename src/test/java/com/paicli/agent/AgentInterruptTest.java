package com.paicli.agent;

import com.paicli.history.ConversationLedger;
import com.paicli.llm.LlmClient;
import com.paicli.runtime.CancellationContext;
import com.paicli.runtime.CancellationToken;
import com.paicli.tool.ToolRegistry;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用户取消之后，对话历史必须还能继续用：每个工具调用后面紧跟它的结果，并且留一条中断标记。
 *
 * <p>改动之前取消后历史里什么痕迹都不留：模型下一轮看到一个没被回答的请求，不知道它被叫停了。
 * 更糟的是回到提示符时不等工作线程退出，线程卡在网络读取上时，用户发下一句会撞上
 * 「调用发出、结果没写」的半截历史（400）；线程醒来再写一条，结果排到新问题后面，之后次次 400。</p>
 *
 * <p>卡住的工具用一个不响应中断的假实现模拟，等价于阻塞在网络读取里的 web_fetch。</p>
 */
class AgentInterruptTest {

    private static final String LATE_RESULT = "LATE-RESULT：作废之后才写回来的工具结果";

    @Test
    void cancelDuringModelResponseLeavesMarkerInsteadOfTheAnswer() {
        CancellationToken token = CancellationContext.startRun();
        try {
            ScriptedClient llm = new ScriptedClient();
            llm.then(answer("这是用户叫停之后才收完的回答"), token::cancel);
            Agent agent = new Agent(llm, new ToolRegistry());

            String result = agent.run("请帮我看下 README");

            assertEquals("⏹️ 已取消当前任务。", result);
            List<LlmClient.Message> history = agent.getConversationHistory();
            assertEquals("请帮我看下 README", history.get(history.size() - 2).content());
            assertEquals(Agent.INTERRUPT_MARKER, history.get(history.size() - 1).content());
            assertFalse(contains(history, "这是用户叫停之后才收完的回答"), "叫停之后收完的回答不进历史");
        } finally {
            CancellationContext.clear(token);
        }
    }

    @Test
    void cancelDuringToolsUsesTheToolVariantAndKeepsCallsPaired() {
        CancellationToken token = CancellationContext.startRun();
        try {
            ScriptedClient llm = new ScriptedClient();
            llm.then(toolCall("call_list", "list_dir", "{\"path\":\".\"}"));
            Agent agent = new Agent(llm, new CancellingToolRegistry());

            agent.run("请列出当前目录");

            List<LlmClient.Message> history = agent.getConversationHistory();
            LlmClient.Message toolResult = history.get(history.size() - 2);
            assertEquals("tool", toolResult.role());
            assertEquals("call_list", toolResult.toolCallId());
            assertEquals(Agent.INTERRUPT_MARKER_DURING_TOOLS, history.get(history.size() - 1).content());
            assertCallsPaired(history);
        } finally {
            CancellationContext.clear(token);
        }
    }

    @Test
    void abandoningABlockedRunSealsHistoryAndDropsItsLateWrites(@TempDir Path tempDir) throws Exception {
        ScriptedClient llm = new ScriptedClient();
        llm.then(toolCall("call_slow", "list_dir", "{\"path\":\".\"}"));
        llm.then(answer("好的，换个问题"));
        BlockingToolRegistry registry = new BlockingToolRegistry();
        Agent agent = new Agent(llm, registry);
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), "interrupt-session");
        agent.setConversationLedger(ledger);

        Thread worker = startRun(agent, "请列出当前目录");
        assertTrue(registry.entered.await(5, TimeUnit.SECONDS), "工具应当已经开始执行并卡住");
        worker.interrupt();
        agent.abandonInterruptedRun();

        List<LlmClient.Message> sealed = agent.getConversationHistory();
        assertEquals("call_slow", sealed.get(sealed.size() - 2).toolCallId());
        assertEquals(Agent.ABANDONED_TOOL_RESULT, sealed.get(sealed.size() - 2).content());
        assertEquals(Agent.INTERRUPT_MARKER_DURING_TOOLS, sealed.get(sealed.size() - 1).content());

        registry.release.countDown();
        worker.join(5_000);
        assertFalse(worker.isAlive());
        assertEquals(sealed, agent.getConversationHistory(), "作废之后旧线程醒来的写入必须全部丢弃");

        CancellationToken next = CancellationContext.startRun();
        try {
            agent.run("换个问题");
        } finally {
            CancellationContext.clear(next);
        }
        List<LlmClient.Message> request = llm.requests.get(llm.requests.size() - 1);
        assertCallsPaired(request);
        assertFalse(contains(request, LATE_RESULT));
        assertTrue(ledger.readAll().stream().noneMatch(entry -> entry.message() != null
                        && LATE_RESULT.equals(entry.message().content())),
                "账本里也不能出现作废之后的写入，否则 /resume 会把它带回来");
        assertTrue(ledger.readAll().stream().anyMatch(entry -> "user_interrupt".equals(entry.source())));
    }

    /** 调用方没有作废（TUI、微信取消时都不等），下一轮开始时自己补齐。 */
    @Test
    void nextRunSealsAPreviousRunThatWasNeverAbandoned() throws Exception {
        ScriptedClient llm = new ScriptedClient();
        llm.then(toolCall("call_slow", "list_dir", "{\"path\":\".\"}"));
        llm.then(answer("好的，换个问题"));
        BlockingToolRegistry registry = new BlockingToolRegistry();
        Agent agent = new Agent(llm, registry);

        Thread worker = startRun(agent, "请列出当前目录");
        assertTrue(registry.entered.await(5, TimeUnit.SECONDS));
        worker.interrupt();

        CancellationToken next = CancellationContext.startRun();
        try {
            agent.run("换个问题");
        } finally {
            CancellationContext.clear(next);
        }
        List<LlmClient.Message> request = llm.requests.get(1);
        assertCallsPaired(request);
        assertTrue(contains(request, Agent.ABANDONED_TOOL_RESULT));
        assertTrue(contains(request, Agent.INTERRUPT_MARKER_DURING_TOOLS));
        assertEquals("换个问题", lastUserContent(request), "中断标记要排在新问题前面");

        registry.release.countDown();
        worker.join(5_000);
        assertFalse(contains(agent.getConversationHistory(), LATE_RESULT));
        assertCallsPaired(agent.getConversationHistory());
    }

    /** 每个带工具调用的 assistant 后面必须紧跟它全部调用的结果，也不能有找不到调用的结果。 */
    private static void assertCallsPaired(List<LlmClient.Message> messages) {
        Set<String> open = new HashSet<>();
        for (LlmClient.Message message : messages) {
            if ("tool".equals(message.role())) {
                assertTrue(open.remove(message.toolCallId()),
                        "工具结果 " + message.toolCallId() + " 找不到紧挨着的调用");
                continue;
            }
            assertTrue(open.isEmpty(), "调用 " + open + " 后面没有紧跟结果就出现了 " + message.role() + " 消息");
            if ("assistant".equals(message.role()) && message.toolCalls() != null) {
                message.toolCalls().forEach(call -> open.add(call.id()));
            }
        }
        assertTrue(open.isEmpty(), "末尾还有没结果的调用: " + open);
    }

    private static boolean contains(List<LlmClient.Message> messages, String text) {
        return messages.stream().anyMatch(message -> message.content() != null && message.content().contains(text));
    }

    private static String lastUserContent(List<LlmClient.Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).role())) {
                return messages.get(i).content();
            }
        }
        return null;
    }

    private static Thread startRun(Agent agent, String input) {
        AtomicReference<CancellationToken> token = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            token.set(CancellationContext.startRun());
            try {
                agent.run(input);
            } finally {
                CancellationContext.clear(token.get());
            }
        }, "interrupt-test-worker") {
            @Override
            public void interrupt() {
                // 和 Main 的 ESC 一样：先置取消标志，再中断线程。
                CancellationToken current = token.get();
                if (current != null) {
                    current.cancel();
                }
                super.interrupt();
            }
        };
        worker.setDaemon(true);
        worker.start();
        return worker;
    }

    private static LlmClient.ChatResponse answer(String content) {
        return new LlmClient.ChatResponse("assistant", content, null, 10, 2);
    }

    private static LlmClient.ChatResponse toolCall(String id, String name, String arguments) {
        return new LlmClient.ChatResponse("assistant", "", List.of(new LlmClient.ToolCall(id, name, arguments)), 10, 2);
    }

    /** 执行工具时用户按了 ESC：先置取消，再交给真实实现，让它返回「用户取消了此次工具调用」。 */
    private static final class CancellingToolRegistry extends ToolRegistry {
        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations,
                                                      java.util.function.Consumer<ToolExecutionResult> onFinished) {
            CancellationContext.current().cancel();
            return super.executeTools(invocations, onFinished);
        }
    }

    /** 卡在网络读取上的工具：中断拉不出来，放行之前一直阻塞，放行后照常返回结果。 */
    private static final class BlockingToolRegistry extends ToolRegistry {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations,
                                                      java.util.function.Consumer<ToolExecutionResult> onFinished) {
            entered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    if (release.await(10, TimeUnit.SECONDS)) {
                        break;
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return invocations.stream()
                    .map(invocation -> new ToolExecutionResult(
                            invocation.id(), invocation.name(), invocation.argumentsJson(),
                            LATE_RESULT, 1L, false, List.of()))
                    .toList();
        }
    }

    private static final class ScriptedClient implements LlmClient {
        private final Queue<ChatResponse> responses = new ArrayDeque<>();
        private final Queue<Runnable> hooks = new ArrayDeque<>();
        private final List<List<Message>> requests = new ArrayList<>();

        void then(ChatResponse response) {
            then(response, () -> { });
        }

        void then(ChatResponse response, Runnable beforeReturn) {
            responses.add(response);
            hooks.add(beforeReturn);
        }

        @Override
        public synchronized ChatResponse chat(List<Message> messages, List<Tool> tools) {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public synchronized ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) {
            requests.add(List.copyOf(messages));
            ChatResponse next = responses.poll();
            if (next == null) {
                throw new IllegalStateException("预期之外的第 " + requests.size() + " 次 LLM 调用");
            }
            hooks.poll().run();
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

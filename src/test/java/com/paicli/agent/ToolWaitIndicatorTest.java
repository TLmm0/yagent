package com.paicli.agent;

import com.paicli.render.PlainRenderer;
import com.paicli.render.Renderer;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ToolWaitIndicatorTest {

    @Test
    void labelMergesRepeatedToolsAndShortensMcpNames() {
        assertEquals("Running web_search ×2, zhipu_search/web_search_prime",
                ToolWaitIndicator.label(List.of(
                        "web_search", "mcp__zhipu_search__web_search_prime", "web_search")));
        assertEquals("Running spawn_agent", ToolWaitIndicator.label(List.of("spawn_agent")));
    }

    /** 跑完一个就从 label 里去掉一个，让用户看到卡住的是哪一个。 */
    @Test
    void finishedToolsDropOutOfTheLabelUntilTheBatchCloses() {
        RecordingRenderer renderer = new RecordingRenderer();
        List<ToolInvocation> invocations = List.of(
                new ToolInvocation("1", "web_search", "{}"),
                new ToolInvocation("2", "web_search", "{}"),
                new ToolInvocation("3", "web_fetch", "{}"));

        try (ToolWaitIndicator indicator = ToolWaitIndicator.start(renderer, invocations)) {
            indicator.finished(result("1", "web_search"));
            indicator.finished(result("3", "web_fetch"));
            // 最后一个跑完不再更新：紧接着就会收起，多画一次只是闪一下
            indicator.finished(result("2", "web_search"));
        }

        assertEquals(List.of(
                "begin:Running web_search ×2, web_fetch",
                "update:Running web_search, web_fetch",
                "update:Running web_search",
                "end"), renderer.events);
    }

    @Test
    void closeIsIdempotentAndLateCallbacksAreIgnored() {
        RecordingRenderer renderer = new RecordingRenderer();
        ToolWaitIndicator indicator = ToolWaitIndicator.start(renderer, List.of(
                new ToolInvocation("1", "web_search", "{}"),
                new ToolInvocation("2", "web_fetch", "{}")));
        indicator.close();
        indicator.close();
        // ESC 后这一轮被作废，卡住的工具过一会儿才跑完
        indicator.finished(result("1", "web_search"));

        assertEquals(List.of("begin:Running web_search, web_fetch", "end"), renderer.events);
    }

    private static ToolExecutionResult result(String id, String name) {
        return new ToolExecutionResult(id, name, "{}", "ok", 1, false, List.of());
    }

    private static final class RecordingRenderer implements Renderer {
        private final Renderer plain = new PlainRenderer();
        final List<String> events = new ArrayList<>();

        @Override
        public void beginToolWait(String label) {
            events.add("begin:" + label);
        }

        @Override
        public void updateToolWait(String label) {
            events.add("update:" + label);
        }

        @Override
        public void endToolWait() {
            events.add("end");
        }

        @Override
        public void start() {
        }

        @Override
        public void close() {
        }

        @Override
        public java.io.PrintStream stream() {
            return plain.stream();
        }

        @Override
        public void appendToolCalls(List<com.paicli.llm.LlmClient.ToolCall> toolCalls) {
        }

        @Override
        public void appendDiff(String filePath, String before, String after) {
        }

        @Override
        public void updateStatus(com.paicli.render.StatusInfo status) {
        }

        @Override
        public com.paicli.hitl.ApprovalResult promptApproval(com.paicli.hitl.ApprovalRequest request) {
            return plain.promptApproval(request);
        }

        @Override
        public int openPalette(String title, List<String> items) {
            return -1;
        }
    }
}

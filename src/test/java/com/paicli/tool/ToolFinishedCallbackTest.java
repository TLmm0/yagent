package com.paicli.tool;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.paicli.mcp.protocol.McpToolDescriptor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 每个工具跑完的那一刻回调，而不是整批结束时：等待提示靠它实时去掉已经跑完的工具，
 * 让用户看到卡住的是哪一个。
 */
class ToolFinishedCallbackTest {

    @Test
    void parallelToolsReportAsEachFinishesAndResultsKeepTheirOrder() {
        ToolRegistry registry = new ToolRegistry();
        register(registry, "slow", args -> {
            sleep(600);
            return "slow done";
        });
        register(registry, "fast", args -> "fast done");
        List<String> finishedOrder = new CopyOnWriteArrayList<>();

        List<ToolRegistry.ToolExecutionResult> results = registry.executeTools(List.of(
                new ToolRegistry.ToolInvocation("1", "mcp__test__slow", "{}"),
                new ToolRegistry.ToolInvocation("2", "mcp__test__fast", "{}")),
                result -> finishedOrder.add(result.name()));

        assertEquals(List.of("mcp__test__fast", "mcp__test__slow"), finishedOrder);
        assertEquals(List.of("1", "2"), results.stream().map(ToolRegistry.ToolExecutionResult::id).toList());
    }

    @Test
    void policyDeniedCallsAreReportedToo() {
        ToolRegistry registry = new ToolRegistry();
        register(registry, "fast", args -> "fast done");
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("随便看看");
        TurnToolPolicy.ToolExposure exposure = policy.expose(List.of(
                new com.paicli.llm.LlmClient.Tool("mcp__test__fast", "", null)));
        List<String> finished = new CopyOnWriteArrayList<>();

        policy.execute(registry, List.of(
                new ToolRegistry.ToolInvocation("1", "mcp__test__fast", "{}"),
                // 本轮没暴露的工具：执行前就被拒（TOOL_NOT_ADVERTISED），也要回调，否则等待提示会一直挂着它
                new ToolRegistry.ToolInvocation("2", "write_file", "{}")),
                exposure, result -> finished.add(result.id()));

        assertEquals(2, finished.size(), finished.toString());
    }

    private static void register(ToolRegistry registry, String name, java.util.function.Function<String, String> invoker) {
        registry.registerMcpTool(new McpToolDescriptor(
                "test", name, McpToolDescriptor.namespaced("test", name), "test tool",
                JsonNodeFactory.instance.objectNode()), invoker);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

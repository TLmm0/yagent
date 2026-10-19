package com.paicli.tool;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.paicli.llm.LlmClient;
import com.paicli.mcp.protocol.McpToolDescriptor;
import com.paicli.web.SearchProvider;
import com.paicli.web.SearchResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配了智谱 Coding Plan 搜索 MCP 时，内置 web_search 走它，搜到的链接能接着 web_fetch。
 *
 * <p>2026-10-14 的事故：内置 web_search 只认按次计费的智谱搜索 API，只订了套餐的账户一直 1113 余额不足；
 * 模型改调 MCP 搜到了结果，但 MCP 文本里的链接不算可信来源，接着 web_fetch 全被 UNGROUNDED_URL 拒绝。</p>
 */
class WebSearchPrimeRoutingTest {
    private static final String PRIME_RESULT =
            "\"[{\\\"title\\\":\\\"Agent 现状\\\",\\\"link\\\":\\\"https://example.com/agent\\\",\\\"content\\\":\\\"摘要\\\"},"
                    + "{\\\"title\\\":\\\"第二条\\\",\\\"link\\\":\\\"https://example.com/second\\\",\\\"content\\\":\\\"\\\"}]\"";

    @Test
    void builtInWebSearchUsesTheSearchMcpAndGroundsItsLinks() {
        List<String> received = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        register(registry, args -> {
            received.add(args);
            return PRIME_RESULT;
        });

        ToolRegistry.ToolExecutionResult result = registry.executeTools(List.of(
                new ToolRegistry.ToolInvocation("s", "web_search", "{\"query\":\"agent 开发现状\",\"top_k\":1}"))).get(0);

        assertEquals(1, received.size());
        assertTrue(received.get(0).contains("\"search_query\":\"agent 开发现状\""), received.get(0));
        assertTrue(result.result().contains("智谱 Coding Plan"), result.result());
        assertTrue(result.result().contains("https://example.com/agent"), result.result());
        assertFalse(result.result().contains("https://example.com/second"), "top_k 要生效");
        assertEquals(List.of("https://example.com/agent"), result.discoveredUrls());
    }

    @Test
    void directMcpSearchCallAlsoGroundsLinksForWebFetch() {
        ToolRegistry registry = new ToolRegistry();
        register(registry, args -> PRIME_RESULT);
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("搜索现在agent开发的形式");
        TurnToolPolicy.ToolExposure exposure = policy.expose(List.of(
                new LlmClient.Tool("mcp__zhipu_search__web_search_prime", "", null),
                new LlmClient.Tool("web_fetch", "", null)));

        ToolRegistry.ToolExecutionResult search = policy.execute(registry, List.of(new ToolRegistry.ToolInvocation(
                "s", "mcp__zhipu_search__web_search_prime", "{\"search_query\":\"agent\"}")), exposure).get(0);
        assertEquals(List.of("https://example.com/agent", "https://example.com/second"), search.discoveredUrls());

        TurnToolPolicy.ToolExposure next = policy.expose(exposure.definitions());
        assertTrue(next.groundedUrls().contains("https://example.com/agent"));
        assertFalse(next.groundedUrls().contains("https://example.com/other"));
    }

    @Test
    void fallsBackToTheProviderWhenTheMcpReturnsSomethingUnexpected() {
        List<String> received = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        register(registry, args -> {
            received.add(args);
            return "MCP error: quota exceeded";
        });
        registry.setSearchProvider(new SearchProvider() {
            public String name() { return "fallback"; }
            public boolean isReady() { return true; }
            public String unavailableHint() { return ""; }
            public List<SearchResult> search(String query, int topK) {
                return List.of(SearchResult.of(1, "兜底结果", "https://fallback.example", ""));
            }
        });

        String text = registry.webSearch("agent", 5);

        assertEquals(1, received.size());
        assertTrue(text.contains("[fallback]") && text.contains("https://fallback.example"), text);
    }

    /**
     * 2026-10-14 实测：搜索 MCP 间歇性不响应，每次都等满 MCP 的 60 秒才退回 provider，屏幕上整整一分钟没动静。
     */
    @Test
    void stopsWaitingForAHangingSearchMcpAndFallsBack() throws Exception {
        CountDownLatch released = new CountDownLatch(1);
        ToolRegistry registry = new ToolRegistry();
        register(registry, args -> {
            try {
                released.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return PRIME_RESULT;
        });
        registry.setSearchProvider(fallbackProvider());
        System.setProperty(ToolRegistry.SEARCH_PRIME_TIMEOUT_PROPERTY, "1");
        try {
            long started = System.nanoTime();
            String text = registry.webSearch("agent", 5);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertTrue(text.contains("[fallback]"), text);
            assertTrue(elapsedMillis < 5_000, "应在超时后立即退回 provider，实际等了 " + elapsedMillis + "ms");
        } finally {
            released.countDown();
            System.clearProperty(ToolRegistry.SEARCH_PRIME_TIMEOUT_PROPERTY);
        }
    }

    @Test
    void skipsTheSearchMcpForAWhileAfterItFails() {
        AtomicInteger calls = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry();
        register(registry, args -> {
            calls.incrementAndGet();
            return "MCP error: quota exceeded";
        });
        registry.setSearchProvider(fallbackProvider());

        String first = registry.webSearch("agent", 5);
        String second = registry.webSearch("agent 2", 5);

        assertEquals(1, calls.get(), "失败一次后冷却期内不该再先等它一轮");
        assertTrue(first.contains("[fallback]") && second.contains("[fallback]"), first + "\n" + second);
    }

    @Test
    void reRegisteringTheSearchMcpEndsTheCooldown() {
        ToolRegistry registry = new ToolRegistry();
        register(registry, args -> "MCP error: quota exceeded");
        registry.setSearchProvider(fallbackProvider());
        registry.webSearch("agent", 5);

        // /mcp restart 会重新注册工具
        register(registry, args -> PRIME_RESULT);
        String text = registry.webSearch("agent", 5);

        assertTrue(text.contains("智谱 Coding Plan"), text);
    }

    @Test
    void retriesTheSearchMcpOnceTheCooldownIsOver() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry();
        register(registry, args -> calls.incrementAndGet() == 1 ? "MCP error: quota exceeded" : PRIME_RESULT);
        registry.setSearchProvider(fallbackProvider());
        System.setProperty(ToolRegistry.SEARCH_PRIME_COOLDOWN_PROPERTY, "1");
        try {
            registry.webSearch("agent", 5);
            Thread.sleep(1_200);
            String text = registry.webSearch("agent", 5);

            assertEquals(2, calls.get());
            assertTrue(text.contains("智谱 Coding Plan"), text);
        } finally {
            System.clearProperty(ToolRegistry.SEARCH_PRIME_COOLDOWN_PROPERTY);
        }
    }

    private static SearchProvider fallbackProvider() {
        return new SearchProvider() {
            public String name() { return "fallback"; }
            public boolean isReady() { return true; }
            public String unavailableHint() { return ""; }
            public List<SearchResult> search(String query, int topK) {
                return List.of(SearchResult.of(1, "兜底结果", "https://fallback.example", ""));
            }
        };
    }

    private static void register(ToolRegistry registry, java.util.function.Function<String, String> invoker) {
        registry.registerMcpTool(new McpToolDescriptor(
                "zhipu_search",
                "web_search_prime",
                McpToolDescriptor.namespaced("zhipu_search", "web_search_prime"),
                "search",
                JsonNodeFactory.instance.objectNode()), invoker);
    }
}

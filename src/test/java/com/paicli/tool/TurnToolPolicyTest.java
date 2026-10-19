package com.paicli.tool;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnToolPolicyTest {
    private static final String INCIDENT_TITLE =
            "阿里员工：作为一名合格的375员工，老板在的时候9点走，老板不在的时候6点半走，老板9点前走了那就跟着走（附Agent面试题）";
    private static final String HALLUCINATED_URL =
            "https://mp.weixin.qq.com/s/X1kQ_5tHZgO-zJfQrN1z2g";

    /**
     * 工具列表不随用户怎么说话而变：标题、续接词、没被词表认出来的说法、「不要联网」，拿到的工具都一样。
     *
     * <p>2026-10-14 的事故：「搜索现在agent开发的形式」因为「搜索」后面跟的「现在」不在正则词表里，
     * 整轮拿不到 web_search，模型读完 web-access skill 找不到工具，只能回答「无法实时联网」。
     * 现在和 Claude Code 一样，工具每轮固定，检查放在调用时。</p>
     */
    @Test
    void exposureNeverDependsOnHowTheUserPhrasedIt() {
        List<String> all = definitions().stream().map(LlmClient.Tool::name).toList();
        for (String input : List.of(
                "搜索现在agent开发的形式",
                INCIDENT_TITLE,
                "打开 Agent 世界的大门：从 Tool Calling 到 MCP",
                "继续",
                "你现在跑一下评测流程，并生成一个测试报告",
                "这个项目里大模型是怎么实际调用的",
                "不要联网，修复代码",
                "修复 browser 模块",
                "")) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(input).expose(definitions());
            assertEquals(all.size(), exposure.advertisedNames().size(), "「" + input + "」");
            assertTrue(exposure.advertisedNames().containsAll(all), "「" + input + "」");
        }
    }

    /**
     * 原来猜意图那层真正要防的事——用户只粘了一个标题，模型照着标题编一个 URL 去抓——
     * 现在由调用时的 URL 来源检查挡住，并且拒绝原因会回灌给模型。搜索本身只是发一个关键词，照常执行。
     */
    @Test
    void bareHeadlineStillBlocksHallucinatedUrlsAtCallTime() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(INCIDENT_TITLE);
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}"),
                invocation("curl", "execute_command", "{\"command\":\"curl " + HALLUCINATED_URL + "\"}"),
                invocation("nav", "mcp__chrome-devtools__new_page", "{\"url\":\"" + HALLUCINATED_URL + "\"}"),
                invocation("search", "web_search", "{\"query\":\"375员工\"}"),
                invocation("file", "read_file", "{\"path\":\"README.md\"}")), exposure);

        assertTrue(policy.visibleToolCalls(List.of(
                toolCall("fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}")), exposure).isEmpty());
        assertEquals(List.of("web_search", "read_file"),
                registry.executed.stream().map(ToolInvocation::name).toList());
        for (int i = 0; i < 3; i++) {
            assertTrue(results.get(i).result().contains("[UNGROUNDED_URL]"), results.get(i).result());
        }
    }

    /**
     * web_search 的结构化结果可以为后续调用授信 URL，但只授信那个精确 URL。
     */
    @Test
    void searchGroundsOnlyTheExactResultUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "1. 目标文章\n   https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");

        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        List<ToolExecutionResult> earlyFetch = policy.execute(registry, List.of(
                invocation("fetch-early", "web_fetch", "{\"url\":\"https://example.com/article\"}")), firstExposure);
        assertTrue(earlyFetch.get(0).result().contains("[UNGROUNDED_URL]"), "搜索之前这个 URL 还没有来源");

        policy.execute(registry, List.of(
                invocation("search", "web_search", "{\"query\":\"目标文章\"}")), firstExposure);
        assertEquals(1, registry.executed.size());

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        List<ToolExecutionResult> allowedFetch = policy.execute(registry, List.of(
                invocation("fetch-ok", "web_fetch", "{\"url\":\"https://example.com/article\"}")), secondExposure);
        assertEquals("fetched", allowedFetch.get(0).result());
        assertEquals(2, registry.executed.size());

        List<ToolExecutionResult> guessedFetch = policy.execute(registry, List.of(
                invocation("fetch-bad", "web_fetch", "{\"url\":\"https://example.com/guessed\"}")), secondExposure);
        assertTrue(guessedFetch.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(2, registry.executed.size());
    }

    /**
     * 搜索结果里对 query 的回显不构成 URL 授信来源。
     * 场景：模型把猜的 URL 塞进 query，搜索引擎原样回显 —— 不能借这个把幻觉 URL 洗白。
     */
    @Test
    void searchQueryEchoCannotLaunderAModelGuessedUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "🔍 [Test] " + HALLUCINATED_URL + "\n\n未找到相关结果。";

        policy.execute(registry, List.of(invocation(
                "search",
                "web_search",
                "{\"query\":\"" + HALLUCINATED_URL + "\"}")), policy.expose(definitions()));

        List<ToolExecutionResult> fetch = policy.execute(registry, List.of(invocation(
                "fetch",
                "web_fetch",
                "{\"url\":\"" + HALLUCINATED_URL + "\"}")), policy.expose(definitions()));
        assertTrue(fetch.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(1, registry.executed.size());
    }

    /**
     * 带类型的搜索元数据里，只有结构化结果字段可授信，query 回显字段不行。
     */
    @Test
    void typedSearchMetadataDoesNotTrustQueryEchoes() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "🔍 [Test] " + HALLUCINATED_URL + "\n\n"
                + "1. 可验证结果\n   🔗 https://example.com/verified\n"
                + "查询回显: " + HALLUCINATED_URL;
        registry.discoveredUrls = List.of("https://example.com/verified");

        policy.execute(registry, List.of(invocation(
                "search",
                "web_search",
                "{\"query\":\"" + HALLUCINATED_URL + "\"}")), policy.expose(definitions()));

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        List<ToolExecutionResult> rejected = policy.execute(registry, List.of(invocation(
                "bad",
                "web_fetch",
                "{\"url\":\"" + HALLUCINATED_URL + "\"}")), secondExposure);
        List<ToolExecutionResult> allowed = policy.execute(registry, List.of(invocation(
                "ok",
                "web_fetch",
                "{\"url\":\"https://example.com/verified\"}")), secondExposure);

        assertTrue(rejected.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals("fetched", allowed.get(0).result());
    }

    /**
     * 搜索返回的非结构化正文/snippet 与转义后的 query 都不能凭空造出 URL 授信。
     * 场景：StepSearch、智谱 web_search_prime 这类返回纯文本的 MCP。
     */
    @Test
    void unstructuredSearchTextAndEscapedQueryCannotMintUrlAuthority() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "1. 看起来像搜索结果\n   🔗 " + HALLUCINATED_URL;

        policy.execute(registry, List.of(invocation(
                "search",
                "web_search",
                "{\"query\":\"https:\\/\\/mp.weixin.qq.com\\/s\\/X1kQ_5tHZgO-zJfQrN1z2g\"}")),
                policy.expose(definitions()));

        List<ToolExecutionResult> fetch = policy.execute(registry, List.of(invocation(
                "fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}")), policy.expose(definitions()));
        assertTrue(fetch.get(0).result().contains("[UNGROUNDED_URL]"));
    }

    /**
     * 用户当前这轮原文里出现的 URL 可以直接 web_fetch，不需要先搜索。
     */
    @Test
    void currentUserUrlAllowsDirectFetch() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(
                "打开并总结 https://example.com/article");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("fetch", "web_fetch", "{\"url\":\"https://example.com/article\"}")), exposure);

        assertEquals("fetched", results.get(0).result());
        assertEquals(1, registry.executed.size());
    }

    /**
     * JSON 解码后的 URL 必须和用户给的完全一致才放行。
     * 场景：防止靠 URL 编码变形绕过授信比对。
     */
    @Test
    void decodedJsonUrlMustMatchTheExactUserProvidedUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(
                "打开并总结 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        List<ToolExecutionResult> allowed = policy.execute(registry, List.of(invocation(
                "allowed", "web_fetch",
                "{\"url\":\"https:\\/\\/example.com\\/article\"}")), exposure);
        List<ToolExecutionResult> rejected = policy.execute(registry, List.of(invocation(
                "rejected", "web_fetch",
                "{\"url\":\"https:\\/\\/example.com\\/guessed\"}")), exposure);

        assertEquals("fetched", allowed.get(0).result());
        assertTrue(rejected.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(1, registry.executed.size());
    }

    /**
     * 本地工具（read_file 等）和浏览器输出里的 URL 都不构成授信来源。
     * 场景：代码、文档、页面快照里写着的链接，不等于用户要访问它。
     */
    @Test
    void localAndBrowserOutputCannotGroundAUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("读取 README.md 并打开 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        registry.readResult = "项目文档链接：https://example.com/untrusted";
        registry.browserResult = "# Pages\n1: https://example.com/article [selected]\n"
                + "2: https://private.example/account";

        policy.execute(registry, List.of(
                invocation("read", "read_file", "{\"path\":\"README.md\"}"),
                invocation("nav", "mcp__chrome-devtools__new_page", "{\"url\":\"https://example.com/article\"}")),
                policy.expose(definitions()));

        TurnToolPolicy.ToolExposure next = policy.expose(definitions());
        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("f1", "web_fetch", "{\"url\":\"https://example.com/untrusted\"}"),
                invocation("f2", "web_fetch", "{\"url\":\"https://private.example/account\"}")), next);
        assertTrue(results.stream().allMatch(r -> r.result().contains("[UNGROUNDED_URL]")));
        assertEquals(2, registry.executed.size());
    }

    /**
     * 浏览器后退/前进不需要新的授信 URL —— 它不产生新的访问目标。
     */
    @Test
    void browserHistoryNavigationDoesNotRequireANewUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"url\",\"url\":\"https://example.com/article\"}")), exposure);

        List<ToolExecutionResult> back = policy.execute(registry, List.of(
                invocation("back", "mcp__chrome-devtools__navigate_page", "{\"type\":\"back\"}"),
                invocation("back2", "mcp__playwright__browser_navigate_back", "{}")), exposure);

        assertTrue(back.stream().noneMatch(r -> r.result().startsWith("🛡️")));
        assertEquals(3, registry.executed.size());
    }

    /**
     * 浏览器导航缺 URL 照样拒；新建标签页要带可信 URL，标签操作要带合法 action。
     */
    @Test
    void browserNavigationAndTabsValidateArguments() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("查看当前标签页的内容");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        for (String arguments : List.of("{}", "{\"type\":\"url\"}")) {
            List<ToolExecutionResult> result = policy.execute(registry, List.of(invocation(
                    "navigate", "mcp__chrome-devtools__navigate_page", arguments)), exposure);
            assertTrue(result.get(0).result().contains("[UNGROUNDED_URL]"), arguments);
        }
        List<ToolExecutionResult> tabs = policy.execute(registry, List.of(
                invocation("list", "mcp__playwright__browser_tabs", "{\"action\":\"list\"}"),
                invocation("close", "mcp__playwright__browser_tabs", "{\"action\":\"close\",\"index\":1}"),
                invocation("new", "mcp__playwright__browser_tabs", "{\"action\":\"new\"}"),
                invocation("bogus", "mcp__playwright__browser_tabs", "{\"action\":\"rename\"}")), exposure);

        assertFalse(tabs.get(0).result().startsWith("🛡️"));
        assertFalse(tabs.get(1).result().startsWith("🛡️"));
        assertTrue(tabs.get(2).result().contains("[UNGROUNDED_URL]"));
        assertTrue(tabs.get(3).result().contains("[TOOL_NOT_ADVERTISED]"));
        assertEquals(2, registry.executed.size());
    }

    /**
     * 联网命令同样走 URL 来源检查：curl 不带 URL 不行，带的 URL 要可信。
     * 不带 URL 的普通联网命令（npm install）不在这里管，由 HITL 审批兜底。
     */
    @Test
    void networkCommandsFollowTheSameUrlRule() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("抓一下 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("ok", "execute_command", "{\"command\":\"curl https://example.com/article\"}"),
                invocation("bad", "execute_command", "{\"command\":\"curl https://example.com/other\"}"),
                invocation("bare", "execute_command", "{\"command\":\"curl -I\"}"),
                invocation("npm", "execute_command", "{\"command\":\"npm install\"}")), exposure);

        assertFalse(results.get(0).result().startsWith("🛡️"));
        assertTrue(results.get(1).result().contains("[UNGROUNDED_URL]"));
        assertTrue(results.get(2).result().contains("[UNGROUNDED_URL]"));
        assertFalse(results.get(3).result().startsWith("🛡️"));
    }

    /**
     * 本轮没暴露的工具一律拒绝：模型编造的工具名，或者只读子 Agent 白名单外的工具。
     */
    @Test
    void toolsOutsideTheExposureAreRejected() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("修复代码");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure readOnly = policy.expose(List.of(tool("read_file")));

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("w", "write_file", "{\"path\":\"a\",\"content\":\"b\"}"),
                invocation("r", "read_file", "{\"path\":\"a\"}")), readOnly);

        assertTrue(results.get(0).result().contains("[TOOL_NOT_ADVERTISED]"));
        assertEquals(List.of("read_file"), registry.executed.stream().map(ToolInvocation::name).toList());
    }

    /**
     * /plan 规划阶段的收窄方式：工具定义照发全量（换列表会让提示词缓存从开头整段失效），
     * 白名单外的调用在执行前拒绝，拒绝原因原样回给模型，渲染层也不展示被拒的调用。
     */
    @Test
    void scopedExposureKeepsAllDefinitionsButRejectsCallsOutsideTheAllowlist() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("把 README 改短");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure full = policy.expose(definitions());
        TurnToolPolicy.ToolExposure scoped = full.restrictCallsTo(Set.of("read_file"), "规划阶段只能读。");

        assertEquals(full.definitions(), scoped.definitions(), "发给模型的工具定义不能变");

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("w", "write_file", "{\"path\":\"a\",\"content\":\"b\"}"),
                invocation("curl", "execute_command", "{\"command\":\"curl https://example.com/x\"}"),
                invocation("r", "read_file", "{\"path\":\"a\"}"),
                invocation("ghost", "no_such_tool", "{}")), scoped);

        assertTrue(results.get(0).result().contains("[TOOL_OUT_OF_SCOPE]: 规划阶段只能读。"));
        assertTrue(results.get(1).result().contains("[TOOL_OUT_OF_SCOPE]"),
                "这一阶段根本不能用的工具先报范围，别让模型先去找 URL 再被拒一次");
        assertFalse(results.get(2).result().startsWith("🛡️"));
        assertTrue(results.get(3).result().contains("[TOOL_NOT_ADVERTISED]"), "根本没有的工具仍按未开放处理");
        assertEquals(List.of("read_file"), registry.executed.stream().map(ToolInvocation::name).toList());
        assertEquals(List.of("read_file"), policy.visibleToolCalls(List.of(
                        toolCall("w", "write_file", "{\"path\":\"a\",\"content\":\"b\"}"),
                        toolCall("r", "read_file", "{\"path\":\"a\"}")), scoped).stream()
                .map(LlmClient.ToolCall::name).toList());
    }

    /**
     * 并行分支之间不共享各自发现的 URL 授信。
     * 隔离性：A 分支搜到的链接不能让 B 分支直接抓取。
     */
    @Test
    void parallelForksDoNotShareDiscoveredUrls() {
        TurnToolPolicy base = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        TurnToolPolicy firstBranch = base.fork();
        TurnToolPolicy secondBranch = base.fork();
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "结果：https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");

        firstBranch.execute(registry, List.of(
                invocation("search", "web_search", "{\"query\":\"标题\"}")), firstBranch.expose(definitions()));

        assertTrue(firstBranch.expose(definitions()).groundedUrls().contains("https://example.com/article"));
        assertTrue(secondBranch.expose(definitions()).groundedUrls().isEmpty());
    }

    /**
     * 同级分支争用浏览器时按租约串行化，释放后下一个才能拿到。
     * 浏览器是独占资源，并行工具执行下必须排队。
     */
    @Test
    void siblingBranchesSerializeBrowserUseUntilTheLeaseIsReleased() throws Exception {
        TurnToolPolicy root = TurnToolPolicy.fromUserInput(
                "打开 https://example.com/one 和 https://example.com/two");
        TurnToolPolicy firstBranch = root.fork();
        TurnToolPolicy secondBranch = root.fork();
        BlockingBrowserRegistry registry = new BlockingBrowserRegistry();
        CountDownLatch secondAttempting = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<List<ToolExecutionResult>> first = executor.submit(() -> {
                try {
                    return firstBranch.execute(registry, List.of(invocation(
                            "first",
                            "mcp__chrome-devtools__new_page",
                            "{\"url\":\"https://example.com/one\"}")),
                            firstBranch.expose(definitions()));
                } finally {
                    firstBranch.releaseBrowserLease();
                }
            });
            assertTrue(registry.firstEntered.await(5, TimeUnit.SECONDS));

            Future<List<ToolExecutionResult>> second = executor.submit(() -> {
                secondAttempting.countDown();
                try {
                    return secondBranch.execute(registry, List.of(invocation(
                            "second",
                            "mcp__chrome-devtools__new_page",
                            "{\"url\":\"https://example.com/two\"}")),
                            secondBranch.expose(definitions()));
                } finally {
                    secondBranch.releaseBrowserLease();
                }
            });
            assertTrue(secondAttempting.await(5, TimeUnit.SECONDS));
            assertFalse(registry.secondEntered.await(200, TimeUnit.MILLISECONDS),
                    "第二个分支应等待第一个分支释放浏览器租约");

            registry.releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);

            assertTrue(registry.secondEntered.await(5, TimeUnit.SECONDS));
            assertEquals(1, registry.peak.get());
        } finally {
            registry.releaseFirst.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /**
     * 下游任务可以继承上游经 web_search 验证过的 URL，同级分支不行。
     */
    @Test
    void dependencyMayInheritTypedSearchContext() {
        TurnToolPolicy root = TurnToolPolicy.fromUserInput("帮我搜索并抓取目标文章");
        TurnToolPolicy searchBranch = root.fork();
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "结果：https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");
        searchBranch.execute(registry, List.of(invocation(
                "search", "web_search", "{\"query\":\"目标文章\"}")),
                searchBranch.expose(definitions()));

        TurnToolPolicy dependent = root.forkWithTrustedUrls(
                List.of(searchBranch.trustedUrlContext()));
        TurnToolPolicy sibling = root.fork();

        assertTrue(dependent.expose(definitions()).groundedUrls().contains("https://example.com/article"));
        assertTrue(sibling.expose(definitions()).groundedUrls().isEmpty());
    }

    private static List<LlmClient.Tool> definitions() {
        return List.of(
                tool("read_file"),
                tool("write_file"),
                tool("execute_command"),
                tool("web_search"),
                tool("web_fetch"),
                tool("save_memory"),
                tool("browser_connect"),
                tool("browser_disconnect"),
                tool("browser_status"),
                tool("mcp__chrome-devtools__new_page"),
                tool("mcp__chrome-devtools__navigate_page"),
                tool("mcp__chrome-devtools__list_pages"),
                tool("mcp__chrome-devtools__select_page"),
                tool("mcp__chrome-devtools__take_snapshot"),
                tool("mcp__chrome-devtools__click"),
                tool("mcp__chrome-devtools__type_text"),
                tool("mcp__chrome-devtools__click_at"),
                tool("mcp__chrome-devtools__file_upload"),
                tool("mcp__chrome-devtools__drop"),
                tool("mcp__playwright__browser_navigate"),
                tool("mcp__playwright__browser_navigate_back"),
                tool("mcp__playwright__browser_snapshot"),
                tool("mcp__playwright__browser_find"),
                tool("mcp__playwright__browser_network_request"),
                tool("mcp__playwright__browser_tabs"),
                tool("mcp__playwright__browser_click"),
                tool("mcp__filesystem__read_file"),
                tool("mcp__browser__unknown_mutation"));
    }

    private static LlmClient.Tool tool(String name) {
        return new LlmClient.Tool(name, name, JsonNodeFactory.instance.objectNode());
    }

    private static ToolInvocation invocation(String id, String name, String arguments) {
        return new ToolInvocation(id, name, arguments);
    }

    private static LlmClient.ToolCall toolCall(String id, String name, String arguments) {
        return new LlmClient.ToolCall(id, name, arguments);
    }

    private static final class RecordingRegistry extends ToolRegistry {
        private final List<ToolInvocation> executed = new ArrayList<>();
        private String searchResult = "searched";
        private List<String> discoveredUrls = List.of();
        private String readResult = "read";
        private String browserResult = "browser";

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations,
                                                      java.util.function.Consumer<ToolExecutionResult> onFinished) {
            executed.addAll(invocations);
            return invocations.stream()
                    .map(invocation -> new ToolExecutionResult(
                            invocation.id(),
                            invocation.name(),
                            invocation.argumentsJson(),
                            "web_search".equals(invocation.name())
                                    ? searchResult
                                    : invocation.name().contains("chrome-devtools") ? browserResult
                                    : "read_file".equals(invocation.name()) ? readResult : "fetched",
                            0,
                            false,
                            List.of(),
                            true,
                            "web_search".equals(invocation.name()) ? discoveredUrls : List.of()))
                    .toList();
        }
    }

    private static final class BlockingBrowserRegistry extends ToolRegistry {
        private final CountDownLatch firstEntered = new CountDownLatch(1);
        private final CountDownLatch secondEntered = new CountDownLatch(1);
        private final CountDownLatch releaseFirst = new CountDownLatch(1);
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations,
                                                      java.util.function.Consumer<ToolExecutionResult> onFinished) {
            int now = active.incrementAndGet();
            peak.updateAndGet(previous -> Math.max(previous, now));
            try {
                ToolInvocation invocation = invocations.get(0);
                if (invocation.argumentsJson().contains("/one")) {
                    firstEntered.countDown();
                    if (!releaseFirst.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("等待测试释放首个浏览器分支超时");
                    }
                } else {
                    secondEntered.countDown();
                }
                return invocations.stream()
                        .map(call -> new ToolExecutionResult(
                                call.id(), call.name(), call.argumentsJson(),
                                "browser", 0, false, List.of()))
                        .toList();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("浏览器租约测试被中断", e);
            } finally {
                active.decrementAndGet();
            }
        }
    }
}

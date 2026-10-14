package com.paicli.tool;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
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
     * 顶层输入只是一个标题时不暴露任何外部工具，模型硬编出来的联网调用一律被拦。
     * 场景：用户只粘了一条新闻标题，没有动作/问题/目标 —— 两次幻觉联网调用返回 [NO_ACTION]、
     * 一次都没执行；本地 read_file 照常可用（有 PathGuard 兜底，碰不到项目外）。
     */
    @Test
    void bareHeadlineExposesNoExternalToolsAndBlocksHallucinatedWebCalls() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(INCIDENT_TITLE);
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}"),
                invocation("search", "web_search", "{\"query\":\"375员工\"}"),
                invocation("file", "read_file", "{\"path\":\"README.md\"}")), exposure);

        assertNoExternalTools(exposure, INCIDENT_TITLE);
        assertTrue(policy.visibleToolCalls(List.of(
                toolCall("fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}")), exposure).isEmpty());
        assertEquals(List.of("read_file"), registry.executed.stream().map(ToolInvocation::name).toList());
        assertEquals(3, results.size());
        assertTrue(results.get(0).result().contains("[NO_ACTION]"), results.get(0).result());
        assertTrue(results.get(1).result().contains("[NO_ACTION]"), results.get(1).result());
    }

    /**
     * 标题里出现的动词（打开、看看…）不能被误判成用户下达的指令。
     * 场景：标题正文本身含动作词，仍必须判为不可执行。
     */
    @Test
    void headlineWordsDoNotBecomeCommands() {
        List<String> headlines = List.of(
                "打开 Agent 世界的大门：从 Tool Calling 到 MCP",
                "搜索改变编程的方式：AI Agent 实战",
                "最新 Agent 面试题 50 道（2026版）",
                "DeepSeek V4 发布：百万上下文真的有用吗？（附面试题）",
                "DeepSeek V4 发布：百万上下文真的有用吗？");

        for (String headline : headlines) {
            assertNoExternalTools(TurnToolPolicy.fromUserInput(headline).expose(definitions()), headline);
        }
    }

    /**
     * web_search 的结构化结果可以为下一轮授信 URL，但只授信那个精确 URL。
     * 场景：第一轮只露 web_search（web_fetch 尚未授信）→ 搜到结果后第二轮才露 web_fetch → 抓已授信 URL 成功、抓模型猜的 URL 被 [UNGROUNDED_URL] 拦下。
     */
    @Test
    void explicitSearchCanGroundOnlyTheExactUrlForTheNextIteration() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "1. 目标文章\n   https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");

        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        assertTrue(firstExposure.advertisedNames().contains("web_search"));
        assertFalse(firstExposure.advertisedNames().contains("web_fetch"));

        List<ToolExecutionResult> searchResults = policy.execute(registry, List.of(
                invocation("search", "web_search", "{\"query\":\"目标文章\"}")), firstExposure);
        assertEquals(1, searchResults.size());
        assertEquals(1, registry.executed.size());

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertTrue(secondExposure.advertisedNames().contains("web_fetch"));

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

        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "search",
                "web_search",
                "{\"query\":\"" + HALLUCINATED_URL + "\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertFalse(secondExposure.advertisedNames().contains("web_fetch"));
        List<ToolExecutionResult> fetch = policy.execute(registry, List.of(invocation(
                "fetch",
                "web_fetch",
                "{\"url\":\"" + HALLUCINATED_URL + "\"}")), secondExposure);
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

        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "search",
                "web_search",
                "{\"query\":\"" + HALLUCINATED_URL + "\"}")), firstExposure);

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
     * 场景：StepSearch MCP 这类返回纯文本的 provider。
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

        TurnToolPolicy.ToolExposure nextExposure = policy.expose(definitions());
        assertFalse(nextExposure.advertisedNames().contains("web_fetch"));
        List<ToolExecutionResult> fetch = policy.execute(registry, List.of(invocation(
                "fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}")), nextExposure);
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

        assertTrue(exposure.advertisedNames().contains("web_fetch"));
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
     * 纯本地任务不受联网授信规则影响，write_file 这类本地工具照常暴露与执行。
     */
    @Test
    void explicitLocalTaskStillExposesAndExecutesLocalTools() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("写一个有语法问题的 Java 文件");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("write", "write_file",
                        "{\"path\":\"Broken.java\",\"content\":\"class Broken {\"}")), exposure);

        assertTrue(exposure.advertisedNames().contains("write_file"));
        assertEquals("fetched", results.get(0).result());
        assertEquals(1, registry.executed.size());
    }

    /**
     * 常见中文祈使句和疑问句必须判为可执行，不能被「只是个标题」这条规则误伤。
     * 回归防线：actionable 判定过严会让正常任务拿不到任何工具。
     */
    @Test
    void commonChineseCommandsAndQuestionsRemainActionable() {
        List<String> commands = List.of(
                "修复登录 bug",
                "实现用户管理",
                "读取README.md",
                "检查代码",
                "运行测试",
                "生成单元测试",
                "重构 UserService",
                "记住：以后默认中文",
                "今天上海天气怎么样",
                "Spring AI 最新版是哪一版",
                "昨天湖人谁赢了");

        for (String command : commands) {
            assertFalse(TurnToolPolicy.fromUserInput(command)
                    .expose(definitions()).definitions().isEmpty(), command);
        }
    }

    /**
     * 先搜索再改写的任务不能被当成纯本地任务而藏掉 web_search。
     */
    @Test
    void explicitSearchBeforeRewriteIsNotMistakenForLocalOnlyWork() {
        for (String request : List.of(
                "请先搜索最新资料，再改写这个标题",
                "帮我查证后改写这个标题",
                "改写这个标题\n补充要求：请联网搜索最新资料")) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(request).expose(definitions());
            assertTrue(exposure.advertisedNames().contains("web_search"),
                    request + " tools=" + exposure.advertisedNames());
        }
    }

    /**
     * 本地工具（read_file 等）输出里的 URL 不构成授信来源。
     * 场景：代码或文档里写着的链接，不等于用户要访问它。
     */
    @Test
    void localToolOutputCannotGroundAUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("读取 README.md 并总结");
        RecordingRegistry registry = new RecordingRegistry();
        registry.readResult = "项目文档链接：https://example.com/untrusted";
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());

        policy.execute(registry, List.of(
                invocation("read", "read_file", "{\"path\":\"README.md\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertFalse(secondExposure.advertisedNames().contains("web_fetch"));
        assertFalse(secondExposure.advertisedNames().contains("mcp__chrome-devtools__new_page"));
    }

    /**
     * 请求里提到浏览器相关代码/文件名，不等于要操作浏览器。
     * 场景：让我看看 BrowserGuard 的实现 —— 该露的是文件读取工具，不是浏览器工具。
     */
    @Test
    void browserCodeReferencesDoNotExposeBrowserCapabilities() {
        for (String request : List.of("修复 browser 模块", "分析 Chrome DevTools MCP")) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(request).expose(definitions());
            assertTrue(exposure.advertisedNames().stream()
                    .noneMatch(name -> name.contains("chrome-devtools")), request);
            assertTrue(exposure.advertisedNames().contains("mcp__filesystem__read_file"), request);
        }
    }

    /**
     * 有授信 URL 时先只露导航（new_page），导航成功后才解锁读取（take_snapshot）。
     * 分级暴露：没到那一步的能力一律不给，click 这类写操作始终不露。
     */
    @Test
    void groundedUrlOnlyOpensBrowserNavigationUntilNavigationSucceeds() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开并总结 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());

        assertTrue(firstExposure.advertisedNames().contains("mcp__chrome-devtools__new_page"));
        assertFalse(firstExposure.advertisedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(firstExposure.advertisedNames().contains("mcp__chrome-devtools__click"));

        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com/article\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertTrue(secondExposure.advertisedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(secondExposure.advertisedNames().contains("mcp__chrome-devtools__list_pages"));
        assertFalse(secondExposure.advertisedNames().contains("mcp__chrome-devtools__select_page"));
        assertFalse(secondExposure.advertisedNames().contains("mcp__chrome-devtools__click"));
    }

    /**
     * 泛泛的浏览器请求且没有 URL 时，不能去窥探用户已打开的标签页。
     * 隐私边界：这种情况只该给 web_search。
     */
    @Test
    void genericBrowserRequestWithoutUrlCannotInspectExistingTabs() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("用浏览器看看这个公众号文章");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        assertTrue(exposure.advertisedNames().contains("web_search"));
        assertTrue(exposure.advertisedNames().stream()
                .noneMatch(name -> name.contains("chrome-devtools")));
    }

    /**
     * 浏览器返回的页面内容/标签列表不能为其它 URL 授信。
     * 场景：快照里出现的第三方链接不等于用户要访问它。
     */
    @Test
    void browserResultCannotGroundUrlsFromOtherTabs() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开并总结 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        registry.browserResult = "# Pages\n1: https://example.com/article [selected]\n"
                + "2: https://private.example/account";
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());

        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com/article\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        List<ToolExecutionResult> unrelatedFetch = policy.execute(registry, List.of(invocation(
                "fetch-private",
                "web_fetch",
                "{\"url\":\"https://private.example/account\"}")), secondExposure);
        assertTrue(unrelatedFetch.get(0).result().contains("[UNGROUNDED_URL]"));
        assertFalse(secondExposure.advertisedNames().contains("mcp__chrome-devtools__list_pages"));
        assertFalse(secondExposure.advertisedNames().contains("mcp__chrome-devtools__select_page"));
        assertEquals(1, registry.executed.size());
    }

    /**
     * 用户明确说了要看当前标签页，才解锁 list_pages / select_page / take_snapshot。
     * 仍然不解锁 click 这类写操作。
     */
    @Test
    void explicitlyRequestedCurrentTabMayExposeSessionReadTools() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("查看当前标签页的内容");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        assertTrue(exposure.advertisedNames().contains("mcp__chrome-devtools__list_pages"));
        assertTrue(exposure.advertisedNames().contains("mcp__chrome-devtools__select_page"));
        assertTrue(exposure.advertisedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(exposure.advertisedNames().contains("mcp__chrome-devtools__click"));
    }

    /**
     * shared 模式下且 agent 没有自己的页面时，只给读操作，不给导航和写操作。
     * 另外此时露 browser_disconnect 而不露 browser_connect（已经连着了）。
     */
    @Test
    void sharedSessionWithoutOwnedPageAllowsExplicitReadsButNotNavigationOrWrites() {
        TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(
                "查看当前标签页的内容", true, false).expose(definitions());

        assertTrue(exposure.advertisedNames().contains("mcp__chrome-devtools__list_pages"));
        assertTrue(exposure.advertisedNames().contains("mcp__chrome-devtools__select_page"));
        assertTrue(exposure.advertisedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(exposure.advertisedNames().contains("mcp__chrome-devtools__navigate_page"));
        assertFalse(exposure.advertisedNames().contains("mcp__chrome-devtools__click"));
        assertTrue(exposure.advertisedNames().contains("browser_disconnect"));
        assertFalse(exposure.advertisedNames().contains("browser_connect"));
    }

    /**
     * shared 模式下 agent 还没有自己的页面时，用 new_page 而不是 navigate_page。
     * 避免把用户正在看的标签页导航走。
     */
    @Test
    void sharedSessionUsesNewPageWhenNoAgentOwnedCurrentPageExists() {
        TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(
                "打开 https://example.com/article", true, false).expose(definitions());

        assertTrue(exposure.advertisedNames().contains("mcp__chrome-devtools__new_page"));
        assertFalse(exposure.advertisedNames().contains("mcp__chrome-devtools__navigate_page"));
        assertFalse(exposure.advertisedNames().contains("mcp__chrome-devtools__take_snapshot"));
    }

    /**
     * 用户顶层明确说回到上一页、看看有哪些标签时，对应能力要放出来。
     */
    @Test
    void topLevelHistoryAndTabManagementPhrasesAreActionable() {
        TurnToolPolicy.ToolExposure history = TurnToolPolicy.fromUserInput(
                "浏览器后退", true, true).expose(definitions());
        TurnToolPolicy.ToolExposure tabs = TurnToolPolicy.fromUserInput(
                "列出标签页", true, false).expose(definitions());

        assertTrue(history.advertisedNames().contains("mcp__chrome-devtools__navigate_page"));
        assertTrue(tabs.advertisedNames().contains("mcp__chrome-devtools__list_pages"));
        assertTrue(tabs.advertisedNames().contains("mcp__chrome-devtools__select_page"));
    }

    /**
     * 读到登录墙时可以露 browser_connect（复用用户登录态），但不因此解锁窥探其它标签。
     */
    @Test
    void loginPageReadEnablesBrowserConnectWithoutOpeningOtherTabs() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开 https://example.com/private");
        RecordingRegistry registry = new RecordingRegistry();

        TurnToolPolicy.ToolExposure navigationExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"url\",\"url\":\"https://example.com/private\"}")), navigationExposure);

        registry.browserResult = "该页面需要登录后才能访问";
        TurnToolPolicy.ToolExposure readExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "snapshot",
                "mcp__chrome-devtools__take_snapshot",
                "{}")), readExposure);

        TurnToolPolicy.ToolExposure loginExposure = policy.expose(definitions());
        assertTrue(loginExposure.advertisedNames().contains("browser_connect"));
        assertFalse(loginExposure.advertisedNames().contains("mcp__chrome-devtools__list_pages"));
        assertFalse(loginExposure.advertisedNames().contains("mcp__chrome-devtools__select_page"));
    }

    /**
     * 页面正文里偶然出现「登录后」字样，不构成需要连接浏览器的信号。
     * 反例防线：避免被页面内容诱导切到 shared 模式。
     */
    @Test
    void ordinaryPageTextMentioningAfterLoginDoesNotEnableBrowserConnect() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开 https://example.com/help");
        RecordingRegistry registry = new RecordingRegistry();
        policy.execute(registry, List.of(invocation(
                "navigate", "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"url\",\"url\":\"https://example.com/help\"}")),
                policy.expose(definitions()));
        registry.browserResult = "完成登录后可以在设置页修改头像。";
        policy.execute(registry, List.of(invocation(
                "snapshot", "mcp__chrome-devtools__take_snapshot", "{}")),
                policy.expose(definitions()));

        assertFalse(policy.expose(definitions()).advertisedNames().contains("browser_connect"));
    }

    /**
     * 浏览器后退/前进不需要新的授信 URL —— 它不产生新的访问目标。
     */
    @Test
    void browserHistoryNavigationDoesNotRequireANewUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"url\",\"url\":\"https://example.com/article\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        List<ToolExecutionResult> result = policy.execute(registry, List.of(invocation(
                "back",
                "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"back\"}")), secondExposure);

        assertFalse(result.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(2, registry.executed.size());
    }

    /**
     * 用户明确要求的那个浏览器控制动作才露出来，不搭售其它控制能力。
     */
    @Test
    void explicitBrowserControlRequestsExposeOnlyRequestedControls() {
        TurnToolPolicy.ToolExposure connect = TurnToolPolicy.fromUserInput("连接 Chrome 浏览器")
                .expose(definitions());
        TurnToolPolicy.ToolExposure disconnect = TurnToolPolicy.fromUserInput("断开 Chrome 浏览器")
                .expose(definitions());
        TurnToolPolicy.ToolExposure status = TurnToolPolicy.fromUserInput("查看浏览器状态")
                .expose(definitions());

        assertTrue(connect.advertisedNames().contains("browser_connect"));
        assertFalse(connect.advertisedNames().contains("browser_disconnect"));
        assertTrue(disconnect.advertisedNames().contains("browser_disconnect"));
        assertTrue(status.advertisedNames().contains("browser_status"));
        assertFalse(TurnToolPolicy.fromUserInput("修复登录 bug").expose(definitions())
                .advertisedNames().contains("browser_status"));
    }

    /**
     * chrome:// 这类特殊 URL 同样要走授信检查，缺 URL 照样拒。
     */
    @Test
    void chromeUrlNavigationStillRejectsMissingUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("查看当前标签页的内容");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        for (String arguments : List.of("{}", "{\"type\":\"url\"}")) {
            List<ToolExecutionResult> result = policy.execute(registry, List.of(invocation(
                    "navigate", "mcp__chrome-devtools__navigate_page", arguments)), exposure);
            assertTrue(result.get(0).result().contains("[UNGROUNDED_URL]"), arguments);
        }
        assertTrue(registry.executed.isEmpty());
    }

    /**
     * Playwright 系 MCP 工具名要被正确归类成导航类还是读取类。
     * 不同 MCP server 的工具命名不同，分级暴露依赖这个分类正确。
     */
    @Test
    void playwrightActualNavigationAndReadAliasesAreClassified() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开并分析 https://example.com/app");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        assertTrue(firstExposure.advertisedNames().contains("mcp__playwright__browser_navigate"));
        assertFalse(firstExposure.advertisedNames().contains("mcp__playwright__browser_snapshot"));

        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__playwright__browser_navigate",
                "{\"url\":\"https://example.com/app\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertTrue(secondExposure.advertisedNames().contains("mcp__playwright__browser_navigate_back"));
        assertTrue(secondExposure.advertisedNames().contains("mcp__playwright__browser_snapshot"));
        assertTrue(secondExposure.advertisedNames().contains("mcp__playwright__browser_find"));
        assertTrue(secondExposure.advertisedNames().contains("mcp__playwright__browser_network_request"));

        List<ToolExecutionResult> back = policy.execute(registry, List.of(invocation(
                "back", "mcp__playwright__browser_navigate_back", "{}")), secondExposure);
        assertFalse(back.get(0).result().contains("[UNGROUNDED_URL]"));
    }

    /**
     * Playwright 的标签读取意图只放行 list / select，不放行其它标签操作。
     */
    @Test
    void playwrightTabsReadIntentAllowsOnlyListAndSelectActions() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("查看当前标签页的内容");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        assertTrue(exposure.advertisedNames().contains("mcp__playwright__browser_tabs"));
        List<ToolExecutionResult> list = policy.execute(registry, List.of(invocation(
                "list", "mcp__playwright__browser_tabs", "{\"action\":\"list\"}")), exposure);
        List<ToolExecutionResult> close = policy.execute(registry, List.of(invocation(
                "close", "mcp__playwright__browser_tabs", "{\"action\":\"close\",\"index\":1}")), exposure);

        assertFalse(list.get(0).result().startsWith("🛡️"));
        assertTrue(close.get(0).result().contains("[TOOL_NOT_ADVERTISED]"));
    }

    /**
     * 用户明确选定某个共享标签后解锁读，但仍不解锁写。
     */
    @Test
    void selectingAnExplicitSharedTabEnablesReadsButNotWrites() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("切换到第2个标签页", true, false);
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure first = policy.expose(definitions());

        policy.execute(registry, List.of(invocation(
                "select", "mcp__chrome-devtools__select_page", "{\"pageIdx\":2}")), first);

        TurnToolPolicy.ToolExposure second = policy.expose(definitions());
        assertTrue(second.advertisedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(second.advertisedNames().contains("mcp__chrome-devtools__click"));
        assertFalse(second.advertisedNames().contains("mcp__chrome-devtools__navigate_page"));
    }

    /**
     * 不认识的浏览器 server 工具在交互意图下保持隐藏。
     * 默认拒绝：分类不出来的能力宁可不给。
     */
    @Test
    void unknownBrowserServerToolStaysHiddenForInteractionIntent() {
        TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(
                "点击当前浏览器页面的登录按钮").expose(definitions());
        assertFalse(exposure.advertisedNames().contains("mcp__browser__unknown_mutation"));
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

        TurnToolPolicy.ToolExposure firstExposure = firstBranch.expose(definitions());
        firstBranch.execute(registry, List.of(
                invocation("search", "web_search", "{\"query\":\"标题\"}")), firstExposure);

        assertTrue(firstBranch.expose(definitions()).advertisedNames().contains("web_fetch"));
        assertFalse(secondBranch.expose(definitions()).advertisedNames().contains("web_fetch"));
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
     * 下游任务可以继承上游经 web_search 验证过的 URL 上下文，但不继承浏览器状态。
     * 对应提示词里那条：依赖分支显式列出的已验证 URL 可用。
     */
    @Test
    void dependencyMayInheritTypedSearchContextWithoutSharingBrowserState() {
        TurnToolPolicy root = TurnToolPolicy.fromUserInput("帮我搜索并抓取目标文章");
        TurnToolPolicy searchBranch = root.fork();
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "结果：https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");
        searchBranch.execute(registry, List.of(invocation(
                "search", "web_search", "{\"query\":\"目标文章\"}")),
                searchBranch.expose(definitions()));
        searchBranch.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com/article\"}")),
                searchBranch.expose(definitions()));

        TurnToolPolicy dependent = root.forkWithTrustedUrls(
                List.of(searchBranch.trustedUrlContext()));
        TurnToolPolicy sibling = root.fork();

        assertTrue(dependent.expose(definitions()).advertisedNames().contains("web_fetch"));
        assertFalse(dependent.expose(definitions()).advertisedNames()
                .contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(sibling.expose(definitions()).advertisedNames().contains("web_fetch"));
    }

    /**
     * 用户说了不许联网时，继承来的搜索上下文也不能翻案。
     * 用户约束优先级最高。
     */
    @Test
    void inheritedSearchContextCannotOverrideExplicitNoWeb() {
        TurnToolPolicy source = TurnToolPolicy.fromUserInput("帮我搜索目标文章");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "结果：https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");
        source.execute(registry, List.of(invocation(
                "search", "web_search", "{\"query\":\"目标文章\"}")), source.expose(definitions()));

        TurnToolPolicy noWeb = TurnToolPolicy.fromUserInput("不需要联网，只根据已有内容")
                .forkWithTrustedUrls(List.of(source.trustedUrlContext()));

        assertFalse(noWeb.expose(definitions()).advertisedNames().contains("web_search"));
        assertFalse(noWeb.expose(definitions()).advertisedNames().contains("web_fetch"));
    }

    /**
     * 用户说不许联网时，即便他自己给了 URL、或命令本身要联网，也一律不放行。
     */
    @Test
    void explicitNoWebOverridesAProvidedUrlAndNetworkCommand() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(
                "不要联网，打开 https://example.com/article");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("fetch", "web_fetch", "{\"url\":\"https://example.com/article\"}"),
                invocation("curl", "execute_command", "{\"command\":\"curl https://example.com/article\"}")), exposure);

        assertFalse(exposure.advertisedNames().contains("web_fetch"));
        assertTrue(registry.executed.isEmpty());
        assertTrue(results.stream().allMatch(result -> result.result().contains("[WEB_FORBIDDEN]")));
    }

    /**
     * 各种别上网、不要联网的常见说法都要能识别并藏掉全部外部工具。
     */
    @Test
    void commonNoWebPhrasesHideExternalTools() {
        for (String request : List.of(
                "请勿联网，修复代码",
                "不许联网，检查 README",
                "不需要联网，直接根据已有内容",
                "不必联网，只分析这段文本",
                "仅使用本地资料完成分析",
                "只根据提供的内容改写",
                "不要再联网，分析这段文本",
                "不要使用浏览器，修复代码",
                "请不要再使用浏览器，修复代码",
                "请别用浏览器，检查 README",
                "请仅基于我提供的内容改写",
                "Please don't open the browser; fix the code",
                "Please do not use the browser; fix the code")) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(request).expose(definitions());
            assertFalse(exposure.advertisedNames().contains("web_search"), request);
            assertFalse(exposure.advertisedNames().contains("web_fetch"), request);
            assertTrue(exposure.advertisedNames().stream()
                    .noneMatch(name -> name.contains("chrome-devtools")), request);
        }
    }

    /**
     * 只说了不要联网但没给任务时，外部工具一个都不能有；本地工具照常给（和其他不可执行输入一样）。
     */
    @Test
    void aNoWebConstraintWithoutATaskExposesNoExternalTools() {
        for (String request : List.of("不要联网", "请别用浏览器", "offline only")) {
            assertNoExternalTools(TurnToolPolicy.fromUserInput(request).expose(definitions()), request);
        }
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
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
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
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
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

    /**
     * 「继续」这类续接词不含祈使词、不是问句，looksActionable 必然判 false，
     * 但本地工具必须照给，外部工具不给。
     */
    @Test
    void continuationKeepsLocalToolsButNotExternalOnes() {
        TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput("继续").expose(definitions());

        assertTrue(exposure.advertisedNames().contains("read_file"), exposure.advertisedNames().toString());
        assertNoExternalTools(exposure, "继续");
    }

    /**
     * 实际踩到的「执行一半就停了」：这几句都是会话第一句，looksActionable 的正则白名单没认出来
     * （「你现在」不是请求前缀、「跑」不在动词表、光杆「怎么……啊」不在问句表），
     * 于是一个工具都没给。模型说完「我先看看……」就结束，或把工具调用写进正文。
     * 现在不管认没认出来，本地工具都要在。
     */
    @Test
    void firstTurnTasksTheRegexMissesStillGetLocalTools() {
        List<String> asks = List.of(
                "你现在跑一下评测流程，并生成一个测试报告",
                "这个想我我怎么切换模型的思考级别啊",
                "现在的底层模型已经用的是我的订阅了吧",
                "可以");

        for (String ask : asks) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(ask).expose(definitions());
            assertTrue(exposure.advertisedNames().contains("read_file"), ask + " → " + exposure.advertisedNames());
            assertTrue(exposure.advertisedNames().contains("execute_command"), ask + " → " + exposure.advertisedNames());
        }
    }

    /**
     * 有上文也不能放宽联网：执行期的 authorize 必须和 expose 用同一条规则，
     * 否则会变成「工具看得见但一调就被拒」，模型会反复重试。
     */
    @Test
    void nonActionableInputDoesNotUnlockNetworkAtExecutionTime() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("继续");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("s", "web_search", "{\"query\":\"随便\"}"),
                invocation("f", "read_file", "{\"path\":\"README.md\"}")), exposure);

        assertTrue(results.get(0).result().contains("[NO_ACTION]"), results.get(0).result());
        List<String> executedNames = registry.executed.stream()
                .map(ToolInvocation::name).toList();
        assertTrue(executedNames.contains("read_file"),
                "本地工具要真的执行到，实际：" + executedNames);
        assertFalse(executedNames.contains("web_search"), executedNames.toString());
    }

    /**
     * 指代当前项目/代码的提问必须拿到工具，哪怕它是会话第一句、不含祈使词。
     *
     * <p>这是实际踩到的坑：用户开一个新会话问「这个项目里大模型是怎么实际调用的」，
     * 拿到 0 个工具。原因是 CHINESE_QUESTION 的词表是穷举的——有「怎么做」「怎么样」
     * 「怎么办」，却没有光杆的「怎么」。继续往词表加词是打地鼠，
     * 「有没有指代当前项目」才是结构性判据。</p>
     */
    @Test
    void questionsAboutTheCurrentProjectAreActionableOnTheFirstTurn() {
        List<String> asks = List.of(
                "这个项目里大模型是怎么实际调用的",
                "这段代码有什么问题",
                "这个项目的MCP客户端是怎么实现的",
                "当前的工具注册逻辑在哪",
                "Main.java 的主循环在做什么");

        for (String ask : asks) {
            List<String> exposed = TurnToolPolicy.fromUserInput(ask)
                    .expose(definitions()).definitions().stream()
                    .map(LlmClient.Tool::name).toList();
            assertTrue(exposed.contains("read_file"),
                    "「" + ask + "」是对当前项目的提问，第一轮就该有本地工具，实际：" + exposed);
        }
    }

    /**
     * 上一条的反面：标题仍判为不可执行，拿不到任何外部工具。
     * looksLikeHeadline 排在新判据之前提前返回，所以标题优先级更高。
     */
    @Test
    void pastedHeadlinesStayNonActionableAfterTheLocalContextSignal() {
        List<String> headlines = List.of(
                "打开 Agent 世界的大门：从 Tool Calling 到 MCP",
                "搜索改变编程的方式：AI Agent 实战",
                "最新 Agent 面试题 50 道（2026版）",
                "DeepSeek V4 发布：百万上下文真的有用吗？");

        for (String headline : headlines) {
            assertNoExternalTools(TurnToolPolicy.fromUserInput(headline).expose(definitions()), headline);
        }
    }

    /**
     * 不可执行的输入只许拿到本地工具：联网、浏览器、浏览器类 MCP 一个都不能出现。
     * {@code mcp__filesystem__*} 不带 url 参数，按本地工具算（见 isPotentialExternalTool）。
     */
    private static void assertNoExternalTools(TurnToolPolicy.ToolExposure exposure, String input) {
        List<String> external = exposure.advertisedNames().stream()
                .filter(name -> name.startsWith("web_") || name.startsWith("browser_")
                        || (name.startsWith("mcp__") && !name.startsWith("mcp__filesystem__")))
                .toList();
        assertTrue(external.isEmpty(), "「" + input + "」不该拿到外部工具，实际：" + external);
    }
}

package com.paicli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;
import com.paicli.web.WebSearchPrimeResults;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一次顶层任务内的工具边界：工具全部可见，检查发生在调用那一刻，只看这次调用本身。
 *
 * <p>2026-10-14 起不再从用户原文猜意图。以前这里用一张正则词表判断「这句话像不像任务」
 * 「有没有要求别联网」「是不是要操作浏览器」，猜不中就在发给模型之前把联网、浏览器工具藏起来。
 * 词表是穷举的，换个说法就漏：「搜索现在 agent 开发的形势」因为「搜索」后面跟的「现在」不在表里，
 * 整轮拿不到 web_search，模型读完 web-access skill 发现工具不在，只能回答「无法实时联网」。
 * 工具凭空消失时模型和用户都不知道原因，比调用被拒还难排查。</p>
 *
 * <p>现在的做法和 Claude Code 一致：工具列表每轮固定，安全靠调用时对动作本身的检查——</p>
 * <ul>
 *   <li>URL 来源：web_fetch、浏览器导航、带 URL 的联网命令，目标 URL 只能来自用户实际提交的原文，
 *       或本执行分支 web_search 结构化结果里的 URL。挡的是「照着标题或记忆编一个 URL 去抓」，
 *       这才是原来猜意图那层真正想防的事，而它从来不依赖猜意图。</li>
 *   <li>本轮没暴露过的工具（如 /plan 规划阶段白名单外的）一律拒绝。</li>
 *   <li>shared 浏览器里改写用户原有标签页、敏感页面单步审批由 {@code BrowserGuard} 管；
 *       MCP 工具、浏览器切换登录态走 HITL 审批。</li>
 * </ul>
 *
 * <p>被拒绝时模型收到带原因的工具结果，能告诉用户是哪一步不让做，而不是误以为自己没有这个能力。</p>
 */
public final class TurnToolPolicy {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern URL_PATTERN = Pattern.compile("(?i)https?://[^\\s<>\\\"'`]+");
    private static final Pattern NETWORK_COMMAND = Pattern.compile(
            "(?i)(?:^|[;&|\\s])(?:curl|wget|httpie|lynx|ssh|scp|sftp|telnet|nc)(?:$|\\s)"
                    + "|(?:^|[;&|\\s])git\\s+(?:clone|fetch|pull)(?:$|\\s)"
                    + "|(?:^|[;&|\\s])gh\\s+(?:api|repo\\s+clone)(?:$|\\s)"
                    + "|(?:^|[;&|\\s])(?:npm|pnpm|yarn|pip|pip3)\\s+(?:install|add|i)(?:$|\\s)"
                    + "|https?://|ssh://|git@");
    private static final Pattern WEB_COMMAND = Pattern.compile(
            "(?i)(?:^|[;&|\\s])(?:curl|wget|httpie|lynx)(?:$|\\s)");
    private static final Set<String> BROWSER_NAVIGATION_TOOLS = Set.of(
            "navigate_page", "new_page", "navigate", "navigate_back", "open");

    private final Set<String> groundedUrls = ConcurrentHashMap.newKeySet();
    private final Set<String> searchResultUrls = ConcurrentHashMap.newKeySet();
    private final BrowserLeaseCoordinator browserLeaseCoordinator;
    private boolean browserLeaseHeld;

    private TurnToolPolicy(String submittedUserInput) {
        String input = submittedUserInput == null ? "" : submittedUserInput.trim();
        this.browserLeaseCoordinator = new BrowserLeaseCoordinator();
        extractUrls(input).stream().map(TurnToolPolicy::normalizeUrl).forEach(groundedUrls::add);
    }

    private TurnToolPolicy(TurnToolPolicy source) {
        this.browserLeaseCoordinator = source.browserLeaseCoordinator;
        this.groundedUrls.addAll(source.groundedUrls);
        this.searchResultUrls.addAll(source.searchResultUrls);
    }

    /**
     * 参数类型是 {@link SubmittedInput} 而不是 String，是这条信任边界的编译期保障：
     * 展开后的 {@link ExpandedInput} 传不进来，所以「可信 URL 只来自用户原文」这条不变量
     * 不依赖调用方记得传对参数。
     */
    public static TurnToolPolicy fromUserInput(SubmittedInput submittedUserInput) {
        return new TurnToolPolicy(submittedUserInput == null ? "" : submittedUserInput.text());
    }

    /**
     * 包私有的字符串入口，只给本包内的测试用。
     *
     * <p>刻意不 public：生产代码在 {@code com.paicli.agent} 包里，够不到这个重载，
     * 只能走 {@link SubmittedInput} 那条。</p>
     */
    static TurnToolPolicy fromUserInput(String submittedUserInput) {
        return fromUserInput(SubmittedInput.of(submittedUserInput));
    }

    /** 已经明确交代过的任务（/plan、派发给子 Agent 的任务），任务文本里的 URL 同样可信。 */
    public static TurnToolPolicy forExplicitTask(String taskText) {
        return new TurnToolPolicy(taskText);
    }

    /** Isolates URL discovery state for a parallel branch. */
    public TurnToolPolicy fork() {
        return new TurnToolPolicy(this);
    }

    /**
     * Creates an isolated child branch that inherits only typed URL provenance
     * from completed dependency branches, never URLs parsed from their prose.
     */
    public TurnToolPolicy forkWithTrustedUrls(Collection<TrustedUrlContext> dependencyContexts) {
        TurnToolPolicy child = fork();
        if (dependencyContexts != null) {
            dependencyContexts.stream()
                    .filter(Objects::nonNull)
                    .flatMap(context -> context.urls().stream())
                    .forEach(url -> {
                        child.groundedUrls.add(url);
                        child.searchResultUrls.add(url);
                    });
        }
        return child;
    }

    /** Opaque, immutable provenance produced by successful web_search calls. */
    public TrustedUrlContext trustedUrlContext() {
        return new TrustedUrlContext(searchResultUrls);
    }

    /**
     * 快照本轮发给模型的工具名和可信 URL，供同一轮响应的调用检查使用。
     * 不按用户原文过滤任何工具；工具范围（{@code RunScope} 白名单）也不删定义，
     * 由调用方用 {@link ToolExposure#restrictCallsTo} 在调用时收窄。
     */
    public ToolExposure expose(List<LlmClient.Tool> definitions) {
        if (definitions == null || definitions.isEmpty()) {
            return ToolExposure.none();
        }
        List<LlmClient.Tool> visible = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (LlmClient.Tool definition : definitions) {
            if (definition == null || definition.name() == null || definition.name().isBlank()) {
                continue;
            }
            visible.add(definition);
            names.add(definition.name());
        }
        return new ToolExposure(visible, names, Set.copyOf(groundedUrls));
    }

    /**
     * Returns only calls that pass the same pre-execution gate. Renderers use this
     * view so a rejected hallucinated call is not presented as an actual fetch.
     */
    public List<LlmClient.ToolCall> visibleToolCalls(List<LlmClient.ToolCall> toolCalls,
                                                     ToolExposure exposure) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return List.of();
        }
        ToolExposure effectiveExposure = exposure == null ? ToolExposure.none() : exposure;
        return toolCalls.stream()
                .filter(Objects::nonNull)
                .filter(toolCall -> toolCall.name() != null)
                .filter(toolCall -> authorize(new ToolInvocation(
                        toolCall.id(),
                        toolCall.name(),
                        toolCall.arguments()), effectiveExposure).allowed())
                .toList();
    }

    /** Execute allowed calls, return synthetic tool results for denials, and learn typed search-result URLs. */
    public List<ToolExecutionResult> execute(ToolRegistry registry,
                                             List<ToolInvocation> invocations,
                                             ToolExposure exposure) {
        return execute(registry, invocations, exposure, null);
    }

    /**
     * 同 {@link #execute(ToolRegistry, List, ToolExposure)}，每个工具有结果时回调 {@code onFinished}：
     * 被策略拒绝的当场回调，放行的在跑完那一刻回调（见 {@link ToolRegistry#executeTools(List, java.util.function.Consumer)}）。
     */
    public List<ToolExecutionResult> execute(ToolRegistry registry,
                                             List<ToolInvocation> invocations,
                                             ToolExposure exposure,
                                             java.util.function.Consumer<ToolExecutionResult> onFinished) {
        Objects.requireNonNull(registry, "registry");
        if (invocations == null || invocations.isEmpty()) {
            return List.of();
        }
        ToolExposure effectiveExposure = exposure == null ? ToolExposure.none() : exposure;

        List<ToolExecutionResult> merged = new ArrayList<>(java.util.Collections.nCopies(invocations.size(), null));
        List<ToolInvocation> allowed = new ArrayList<>();
        List<Integer> allowedIndexes = new ArrayList<>();
        for (int i = 0; i < invocations.size(); i++) {
            ToolInvocation invocation = invocations.get(i);
            Decision decision = authorize(invocation, effectiveExposure);
            if (decision.allowed()) {
                allowed.add(invocation);
                allowedIndexes.add(i);
            } else {
                ToolExecutionResult blocked = blockedResult(invocation, decision);
                merged.set(i, blocked);
                if (onFinished != null) {
                    onFinished.accept(blocked);
                }
            }
        }

        if (!allowed.isEmpty()) {
            if (allowed.stream().anyMatch(invocation -> isBrowserTool(invocation.name()))) {
                acquireBrowserLease();
            }
            // 实际执行逻辑在这
            List<ToolExecutionResult> executed = registry.executeTools(allowed, onFinished);
            int resultCount = executed == null ? 0 : executed.size();
            for (int i = 0; i < allowed.size(); i++) {
                ToolExecutionResult result = i < resultCount
                        ? executed.get(i)
                        : missingResult(allowed.get(i));
                merged.set(allowedIndexes.get(i), result);
                observe(result);
            }
        }
        return List.copyOf(merged);
    }

    /** Release this branch's browser lease after its complete task lifecycle. */
    public void releaseBrowserLease() {
        if (!browserLeaseHeld) {
            return;
        }
        browserLeaseCoordinator.lock.unlock();
        browserLeaseHeld = false;
    }

    private void acquireBrowserLease() {
        if (browserLeaseHeld) {
            return;
        }
        browserLeaseCoordinator.lock.lock();
        browserLeaseHeld = true;
    }

    private Decision authorize(ToolInvocation invocation, ToolExposure exposure) {
        if (invocation == null || invocation.name() == null || invocation.name().isBlank()) {
            return Decision.deny(ReasonCode.TOOL_NOT_ADVERTISED, "模型返回了无效工具调用。");
        }
        String name = invocation.name();
        // 先于 URL 检查：这一阶段根本不能调的工具，回一句「先用 web_search」只会让模型白绕一圈再被拒
        if (exposure.outOfScope(name)) {
            return Decision.deny(ReasonCode.TOOL_OUT_OF_SCOPE, exposure.outOfScopeReason());
        }
        boolean networkCommand = isNetworkCommand(invocation);

        List<String> argumentUrls = extractInvocationUrls(invocation.argumentsJson());
        if (isBrowserTabsTool(name)) {
            String action = jsonText(invocation.argumentsJson(), "action").trim().toLowerCase(Locale.ROOT);
            if (!Set.of("list", "select", "new", "close").contains(action)) {
                return Decision.deny(ReasonCode.TOOL_NOT_ADVERTISED,
                        "浏览器标签页操作缺少可验证的 action。");
            }
            if ("new".equals(action) && argumentUrls.isEmpty()) {
                return Decision.deny(ReasonCode.UNGROUNDED_URL,
                        "新建浏览器标签页没有可信 URL 来源。");
            }
        }
        if (isWebFetchTool(name) && argumentUrls.isEmpty()) {
            return Decision.deny(ReasonCode.UNGROUNDED_URL,
                    "web_fetch 的 URL 没有可信来源。需要定位页面时先使用 web_search，不能猜测 URL。");
        }
        if (isBrowserNavigationTool(name)
                && argumentUrls.isEmpty()
                && !isBrowserHistoryNavigation(invocation)) {
            return Decision.deny(ReasonCode.UNGROUNDED_URL,
                    "浏览器导航没有可验证的 URL。需要定位页面时先使用 web_search，不能猜测 URL。");
        }
        if ((isWebFetchTool(name) || isBrowserTool(name) || networkCommand)
                && !argumentUrls.isEmpty()
                && argumentUrls.stream().map(TurnToolPolicy::normalizeUrl)
                .anyMatch(url -> !exposure.groundedUrls().contains(url))) {
            return Decision.deny(ReasonCode.UNGROUNDED_URL,
                    "目标 URL 不在当前顶层用户输入或本轮可信发现结果中。需要定位页面时先使用 web_search，不能猜测 URL。");
        }
        if (isWebCommand(invocation) && argumentUrls.isEmpty()) {
            return Decision.deny(ReasonCode.UNGROUNDED_URL,
                    "联网命令没有可验证的 URL 来源。请使用 web_search 获取入口，不能用命令绕过 URL 校验。");
        }
        if (!exposure.advertisedNames().contains(name)) {
            return Decision.deny(ReasonCode.TOOL_NOT_ADVERTISED,
                    "该工具未向本轮模型开放。不要伪造或绕过当前工具边界。");
        }
        return Decision.allow();
    }

    /** 只从结构化搜索结果里学可信 URL；抓取正文、浏览器输出永远不授信。 */
    private void observe(ToolExecutionResult result) {
        if (!isSuccessfulResult(result) || !isWebSearchTool(result.name())) {
            return;
        }
        result.discoveredUrls().stream()
                .filter(TurnToolPolicy::isHttpUrl)
                .map(TurnToolPolicy::normalizeUrl)
                .forEach(url -> {
                    groundedUrls.add(url);
                    searchResultUrls.add(url);
                });
    }

    private static boolean isSuccessfulResult(ToolExecutionResult result) {
        if (result == null || !result.successful() || result.timedOut()
                || result.result() == null || result.result().isBlank()) {
            return false;
        }
        String text = result.result().stripLeading();
        return !text.startsWith("🛡️")
                && !text.startsWith("❌")
                && !text.startsWith("[HITL]")
                && !text.startsWith("工具执行失败")
                && !text.startsWith("工具执行超时")
                && !text.startsWith("未知工具")
                && !text.startsWith("搜索失败")
                && !text.startsWith("抓取失败");
    }

    private static ToolExecutionResult blockedResult(ToolInvocation invocation, Decision decision) {
        return new ToolExecutionResult(
                invocation == null ? "" : invocation.id(),
                invocation == null ? "" : invocation.name(),
                invocation == null ? "{}" : invocation.argumentsJson(),
                "🛡️ 工具调用已拒绝 [" + decision.code() + "]: " + decision.message(),
                0,
                false,
                List.of());
    }

    private static ToolExecutionResult missingResult(ToolInvocation invocation) {
        return new ToolExecutionResult(
                invocation.id(),
                invocation.name(),
                invocation.argumentsJson(),
                "工具执行失败: 执行器未返回对应结果",
                0,
                false,
                List.of());
    }

    private static boolean isWebSearchTool(String name) {
        String lower = normalizedName(name);
        return "web_search".equals(lower) || lower.endsWith("__web_search")
                || WebSearchPrimeResults.isSearchPrimeTool(lower);
    }

    private static boolean isWebFetchTool(String name) {
        String lower = normalizedName(name);
        return "web_fetch".equals(lower) || lower.endsWith("__web_fetch");
    }

    private static boolean isBrowserTool(String name) {
        String lower = normalizedName(name);
        return lower.startsWith("browser_")
                || lower.startsWith("mcp__chrome-devtools__")
                || lower.startsWith("mcp__browser__")
                || lower.startsWith("mcp__playwright__");
    }

    static boolean isBrowserToolName(String name) {
        return isBrowserTool(name);
    }

    private static boolean isBrowserNavigationTool(String name) {
        return isBrowserTool(name) && BROWSER_NAVIGATION_TOOLS.contains(browserLocalName(name));
    }

    private static boolean isBrowserTabsTool(String name) {
        return isBrowserTool(name) && "tabs".equals(browserLocalName(name));
    }

    private static boolean isBrowserHistoryNavigation(ToolInvocation invocation) {
        if (invocation == null) {
            return false;
        }
        String localName = browserLocalName(invocation.name());
        if ("navigate_back".equals(localName)) {
            return true;
        }
        if (!"navigate_page".equals(localName)) {
            return false;
        }
        String type = jsonText(invocation.argumentsJson(), "type").trim().toLowerCase(Locale.ROOT);
        return Set.of("back", "forward", "reload").contains(type);
    }

    private static String browserLocalName(String name) {
        String lower = normalizedName(name);
        int marker = lower.lastIndexOf("__");
        if (marker >= 0 && marker + 2 < lower.length()) {
            lower = lower.substring(marker + 2);
        }
        return lower.startsWith("browser_") ? lower.substring("browser_".length()) : lower;
    }

    private static String normalizedName(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isNetworkCommand(ToolInvocation invocation) {
        if (invocation == null || !"execute_command".equals(invocation.name())) {
            return false;
        }
        return NETWORK_COMMAND.matcher(jsonText(invocation.argumentsJson(), "command", "cmd")).find();
    }

    private static boolean isWebCommand(ToolInvocation invocation) {
        if (invocation == null || !"execute_command".equals(invocation.name())) {
            return false;
        }
        return WEB_COMMAND.matcher(jsonText(invocation.argumentsJson(), "command", "cmd")).find();
    }

    private static String jsonText(String json, String... names) {
        if (json == null || json.isBlank()) {
            return "";
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            for (String name : names) {
                JsonNode value = root.path(name);
                if (value.isTextual()) {
                    return value.asText();
                }
            }
        } catch (Exception ignored) {
            // Invalid JSON is handled by the ordinary tool execution path.
        }
        return "";
    }

    /** Extract URLs from decoded JSON string values, not from their escaped wire representation. */
    private static List<String> extractInvocationUrls(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> urls = new ArrayList<>();
            collectJsonTextUrls(MAPPER.readTree(json), urls);
            return urls;
        } catch (Exception ignored) {
            return extractUrls(json);
        }
    }

    private static void collectJsonTextUrls(JsonNode node, List<String> urls) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isTextual()) {
            urls.addAll(extractUrls(node.asText()));
            return;
        }
        if (node.isContainerNode()) {
            node.elements().forEachRemaining(child -> collectJsonTextUrls(child, urls));
        }
    }

    private static List<String> extractUrls(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> urls = new ArrayList<>();
        Matcher matcher = URL_PATTERN.matcher(text);
        while (matcher.find()) {
            String candidate = stripTrailingPunctuation(matcher.group());
            if (!candidate.isBlank()) {
                urls.add(candidate);
            }
        }
        return urls;
    }

    private static String stripTrailingPunctuation(String value) {
        int end = value == null ? 0 : value.length();
        while (end > 0 && ").,;!?，。；！？）]}".indexOf(value.charAt(end - 1)) >= 0) {
            end--;
        }
        return value == null ? "" : value.substring(0, end);
    }

    private static String normalizeUrl(String value) {
        String candidate = stripTrailingPunctuation(value == null ? "" : value.trim());
        try {
            URI uri = URI.create(candidate);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (scheme.isBlank() || host.isBlank()) {
                return candidate;
            }
            URI normalized = new URI(
                    scheme,
                    uri.getUserInfo(),
                    host,
                    uri.getPort(),
                    uri.getPath(),
                    uri.getQuery(),
                    null);
            String result = normalized.toASCIIString();
            if (result.endsWith("/") && uri.getQuery() == null) {
                result = result.substring(0, result.length() - 1);
            }
            return result;
        } catch (Exception ignored) {
            return candidate;
        }
    }

    private static boolean isHttpUrl(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(value.trim());
            return ("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public enum ReasonCode {
        UNGROUNDED_URL,
        TOOL_NOT_ADVERTISED,
        TOOL_OUT_OF_SCOPE
    }

    /**
     * Cannot be instantiated by callers. Its URLs originate only from this
     * policy's sanitized web_search observation path.
     */
    public static final class TrustedUrlContext {
        private final Set<String> urls;

        private TrustedUrlContext(Collection<String> urls) {
            this.urls = urls == null ? Set.of() : Set.copyOf(urls);
        }

        public Set<String> urls() {
            return urls;
        }
    }

    private static final class BrowserLeaseCoordinator {
        private final ReentrantLock lock = new ReentrantLock(true);
    }

    private record Decision(boolean allowed, ReasonCode code, String message) {
        static Decision allow() {
            return new Decision(true, null, "");
        }

        static Decision deny(ReasonCode code, String message) {
            return new Decision(false, code, message);
        }
    }

    /**
     * @param callableNames 这一轮允许调用的工具名，{@code null} 表示发给模型的都能调
     * @param outOfScopeReason 调用 {@code callableNames} 之外的工具时回给模型的说明
     */
    public record ToolExposure(List<LlmClient.Tool> definitions,
                               Set<String> advertisedNames,
                               Set<String> groundedUrls,
                               Set<String> callableNames,
                               String outOfScopeReason) {
        public ToolExposure {
            definitions = definitions == null ? List.of() : List.copyOf(definitions);
            advertisedNames = advertisedNames == null ? Set.of() : Set.copyOf(advertisedNames);
            groundedUrls = groundedUrls == null ? Set.of() : Set.copyOf(groundedUrls);
            callableNames = callableNames == null ? null : Set.copyOf(callableNames);
            outOfScopeReason = outOfScopeReason == null || outOfScopeReason.isBlank()
                    ? "该工具在当前阶段不可用。"
                    : outOfScopeReason;
        }

        public ToolExposure(List<LlmClient.Tool> definitions,
                            Set<String> advertisedNames,
                            Set<String> groundedUrls) {
            this(definitions, advertisedNames, groundedUrls, null, null);
        }

        public static ToolExposure none() {
            return new ToolExposure(List.of(), Set.of(), Set.of());
        }

        /**
         * 工具定义照发，调用时只放行 {@code allowlist} 里的，其余按 {@code reason} 拒绝。
         *
         * <p>不从定义里删：工具定义排在提示词前缀的最前面，换一套列表，提示词缓存就从开头整段失效。
         * /plan 规划阶段原来就是删定义，进入规划时整段历史按原价重算，批准执行换回全量时规划那几轮又算一遍。</p>
         */
        public ToolExposure restrictCallsTo(Set<String> allowlist, String reason) {
            return new ToolExposure(definitions, advertisedNames, groundedUrls, allowlist, reason);
        }

        private boolean outOfScope(String name) {
            return callableNames != null && advertisedNames.contains(name) && !callableNames.contains(name);
        }
    }
}

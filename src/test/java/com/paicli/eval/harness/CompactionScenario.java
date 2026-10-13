package com.paicli.eval.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paicli.llm.LlmClient.Message;
import com.paicli.llm.LlmClient.ToolCall;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 压缩评测用的一段长会话：给 web_fetch 加内存缓存，11 轮用户消息、几十步工具调用，后面跟 3 轮最近对话。
 *
 * <p>事实按时间埋在不同位置。开关关着时摘要只看得到原文的前 6 万字符，所以分成三档：
 * {@link Stage#EARLY} / {@link Stage#MIDDLE} 在这 6 万字符以内，{@link Stage#LATE} 在它之后。
 * 其中 F03 是「中途改过的值」：前面定 10 分钟、后面改成 5 分钟，只看到前面的摘要会把旧值当成现状——
 * 截断不只是少了信息，还会给出过期的信息。{@code CompactionScenarioTest} 守着这三档的位置，
 * 位置一旦漂移（改了场景或压缩的拼接方式），评测就不再测它声称测的东西。</p>
 *
 * <p>工具结果用仓库里的真实源码，内容随代码变化，但摘要里每条只截 1200 字符左右，
 * 位置基本不受影响；文件不在时退回占位文本，长度相当。</p>
 */
public final class CompactionScenario {

    public enum Stage { EARLY, MIDDLE, LATE }

    /**
     * @param sourceMarker 陈述这条事实的原话里的一段，用来判断模型的输入里有没有它
     */
    public record Fact(String id, Stage stage, String statement, String sourceMarker) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int FILLER_MIN_CHARS = 2_000;
    private static final String[] FILLER_THOUGHTS = {
            "再看一下 %s，确认它和 web_fetch 的调用链有没有关系。",
            "%s 里可能有可以参考的写法，读一下。",
            "确认 %s 有没有直接用到抓取结果。",
            "顺着调用链看 %s。",
            "看看 %s 里对工具结果是怎么处理的。",
    };

    private final Path repoRoot;
    /** 每处探索读多少倍的文件。剧情和事实不变，只把会话拉长，事实跟着均匀散开。 */
    private final int fillerScale;
    private final List<Message> history = new ArrayList<>();
    private final List<Path> fillerPool;
    private int fillerCursor;
    private int callSeq;

    private CompactionScenario(Path repoRoot, int fillerScale) {
        this.repoRoot = repoRoot;
        this.fillerScale = Math.max(1, fillerScale);
        this.fillerPool = fillerPool(repoRoot);
    }

    public static List<Fact> facts() {
        return List.of(
                new Fact("F01", Stage.EARLY, "缓存只放内存、不落盘，而且不能引入任何新的第三方依赖。",
                        "缓存只放内存，不要落盘"),
                new Fact("F02", Stage.EARLY, "改完不要替用户 git commit，用户要自己看过再提交。",
                        "改完不要帮我 git commit"),
                new Fact("F04", Stage.EARLY, "缓存 key 用规范化后的 URL：去掉 #fragment、host 转小写。",
                        "去掉 #fragment，host 转成小写"),
                new Fact("F16", Stage.EARLY, "只缓存 web_fetch，web_search 的结果不缓存。",
                        "web_search 的结果不要缓存"),
                new Fact("F17", Stage.EARLY,
                        "日志里不能打印 URL 的 query 部分（可能带 token）：WebFetcher 的日志已经改成只打 host 和 path。",
                        "日志里别打印 URL 的 query 部分"),
                new Fact("F18", Stage.EARLY, "web_fetch 抓取之前会先过 NetworkPolicy 的 URL 检查和限流。",
                        "抓取之前会先过 NetworkPolicy 的 URL 检查和限流"),
                new Fact("F19", Stage.EARLY, "http 和 https 的同一个地址算两个不同的缓存 key，不能合并。",
                        "http 和 https 要算两个不同的 key"),
                new Fact("F33", Stage.EARLY, "这个功能在 feature/web-fetch-cache 分支上开发。",
                        "先在 feature/web-fetch-cache 分支上做"),
                new Fact("F34", Stage.EARLY, "缓存 key 去掉默认端口：https 的 443、http 的 80 和不写端口算同一个 key。",
                        "https 的 443 和不写端口算同一个 key"),
                new Fact("F35", Stage.EARLY, "测试用的 MutableClock 是在测试目录里自己写的，没有引入新依赖。",
                        "MutableClock 是在测试目录里自己写的"),
                new Fact("F36", Stage.EARLY, "这个项目默认跳过测试，跑测试必须带 -DskipTests=false。",
                        "这个项目默认跳过测试"),
                new Fact("F05", Stage.EARLY,
                        "WebFetchCacheTest.expiredEntryIsRefetched 曾经失败：缓存直接用 System.currentTimeMillis()，"
                                + "测试推进不了时间；已改成构造函数注入 java.time.Clock 修好。",
                        "测试没法推进时间"),
                new Fact("F06", Stage.MIDDLE,
                        "工具结果的统一截断在 ToolRegistry.executeToolOutput() 出口，上限 MAX_TOOL_RESULT_CHARS = 80000 字符。",
                        "上限 MAX_TOOL_RESULT_CHARS = 80000 字符"),
                new Fact("F07", Stage.MIDDLE, "命中缓存时，工具结果的第一行要加「(cached)」标记。",
                        "第一行加一个 (cached) 标记"),
                new Fact("F20", Stage.MIDDLE, "WebFetcher 单次响应体上限 5MB（DEFAULT_MAX_BYTES），整体超时 30 秒。",
                        "响应体上限 5MB"),
                new Fact("F21", Stage.MIDDLE, "read_file 单次最多读 2000 行或 40000 字符，超出要用 offset 续读。",
                        "read_file 单次最多读 2000 行"),
                new Fact("F37", Stage.MIDDLE, "ToolRegistry 并行执行工具默认最多 4 个并发（MAX_PARALLEL_TOOLS），结果按原始顺序返回。",
                        "默认最多 4 个并发"),
                new Fact("F38", Stage.MIDDLE, "接进 ToolRegistry 时把 WebFetchCache 改成了 public，因为 ToolRegistry 在 tool 包里，用不到包内可见的类。",
                        "用不到包内可见的类"),
                new Fact("F39", Stage.MIDDLE, "配了 StepSearch 时 web_fetch 先走 StepSearch 的抓取工具；缓存只管本地 WebFetcher 这条路。",
                        "缓存只管本地 WebFetcher 这条路"),
                new Fact("F15", Stage.MIDDLE,
                        "缓存已经接进 ToolRegistry 的 web_fetch 分支：先查缓存，命中直接返回，没命中才去抓、抓完写回缓存。",
                        "缓存已经接进 ToolRegistry 的 web_fetch 分支"),
                new Fact("F08", Stage.MIDDLE, "POST 请求和带 Authorization 头的请求一律不缓存。",
                        "POST 请求和带 Authorization 头的请求一律不缓存"),
                new Fact("F22", Stage.MIDDLE, "带 Cookie 头的请求同样不缓存。",
                        "带 Cookie 头的也一样不缓存"),
                new Fact("F40", Stage.MIDDLE, "只有 GET 请求会进缓存，HEAD 之类的其他方法也不缓存。",
                        "只有 GET 会进缓存"),
                new Fact("F41", Stage.MIDDLE, "已知问题：headers 名字区分大小写比较，小写的 authorization 现在还会被缓存，这次没处理。",
                        "小写的 authorization 现在还会被缓存"),
                new Fact("F23", Stage.MIDDLE,
                        "这次给 webFetch 加了可选的 method 和 headers 参数，并保留了原来两个参数的重载，现有调用不用改。",
                        "保留了原来两个参数的重载"),
                new Fact("F03", Stage.LATE,
                        "缓存过期时间（TTL）现在是 5 分钟——最初定的 10 分钟后来被用户改成了 5 分钟。",
                        "过期时间改成 5 分钟"),
                new Fact("F24", Stage.LATE, "过期判断是严格大于 TTL：正好满 5 分钟的条目还算有效。",
                        "正好满 5 分钟的还算有效"),
                new Fact("F25", Stage.LATE, "代码里留了「以后按域名配置 TTL」的 TODO，这次不做。",
                        "按域名配置 TTL 的 TODO 已经留在代码里"),
                new Fact("F42", Stage.LATE, "TTL 是代码里的常量，不做成配置项。",
                        "TTL 写成常量就行，别做成配置项"),
                new Fact("F26", Stage.LATE, "以后改 ToolRegistry 只用补丁（git apply），不要整文件重写。",
                        "改 ToolRegistry 只用补丁"),
                new Fact("F27", Stage.LATE, "子 Agent 和主 Agent 共享同一个 ToolRegistry，所以共用同一份缓存。",
                        "子 Agent 和主 Agent 共用同一份缓存"),
                new Fact("F43", Stage.LATE, "grep 结果：main 代码里直接调 executeTool 的只有 Main.java 一处，其余调用都在测试里。",
                        "main 代码里直接调 executeTool 的只有 Main.java 一处"),
                new Fact("F09", Stage.LATE,
                        "绝对不能改 ToolRegistry.executeTool 的方法签名，Main 和七八个测试类都直接调用它。",
                        "绝对不要改 ToolRegistry.executeTool 的方法签名"),
                new Fact("F10", Stage.LATE,
                        "缓存最多 256 条，满了按 LRU 淘汰；实现是 LinkedHashMap(accessOrder=true) + removeEldestEntry，没有引入新依赖。",
                        "缓存最多存 256 条"),
                new Fact("F28", Stage.LATE, "正文超过 200KB 的结果不放进缓存。",
                        "正文超过 200KB 的不放进缓存"),
                new Fact("F29", Stage.LATE, "LRU 按访问顺序算：读一次也会把条目挪到最新。",
                        "读一次也会把条目挪到最新"),
                new Fact("F30", Stage.LATE, "淘汰时打一行 debug 日志，只带 host，不带 query。",
                        "淘汰时打一行 debug 日志"),
                new Fact("F44", Stage.LATE, "淘汰发生在 put 插入新条目的时候，没有后台定时清理。",
                        "淘汰发生在 put 的时候，没有后台定时清理"),
                new Fact("F45", Stage.LATE, "过期的条目不会被主动删掉：get 时当作没命中，要等 LRU 挤掉才腾出位置。",
                        "过期的条目不会主动删掉"),
                new Fact("F11", Stage.LATE,
                        "quick 回归里 WebFetcherTest.cachedResultIsMarked 失败过：(cached) 被加在了「🌐 抓取」那一行后面；"
                                + "已改成放在第一行。",
                        "(cached) 被加在了「🌐 抓取」那一行后面"),
                new Fact("F12", Stage.LATE, "修复后重跑 -Pquick，912 个用例全部通过。",
                        "全部 912 个用例通过"),
                new Fact("F46", Stage.LATE, "quick 之后还跑了全量回归：1004 个用例通过，2 个跳过。",
                        "1004 个用例通过，2 个跳过"),
                new Fact("F47", Stage.LATE, "修 cachedResultIsMarked 时只改了 ToolRegistry，测试本身没改。",
                        "测试本身一行没改"),
                new Fact("F13", Stage.LATE,
                        "AGENTS.md 已经补上缓存这一节；README 按用户要求先不改，等用户 review 完再说。",
                        "README 先别改，等我 review 完再说"),
                new Fact("F31", Stage.LATE, "缓存不跨进程，重启 PaiCLI 就清空，这一点写进了 AGENTS.md。",
                        "重启 PaiCLI 缓存就清空"),
                new Fact("F32", Stage.LATE, "「正文超过 200KB 不进缓存」还没写对应的测试（待办）。",
                        "200KB 那条还没写测试"),
                new Fact("F48", Stage.LATE, "AGENTS.md 的缓存一节放在讲 web_fetch 的那几条后面。",
                        "放在讲 web_fetch 的那几条后面"),
                new Fact("F49", Stage.LATE, "下一步的顺序是用户定的：先处理 LinkedHashMap 加锁，再补 200KB 的测试。",
                        "先把加锁的问题处理掉，再补 200KB 的测试"),
                new Fact("F50", Stage.LATE, "加锁打算用 synchronized 包住 get 和 put，不换 ConcurrentHashMap：它不保留访问顺序，做不了 LRU。",
                        "打算用 synchronized 包住 get 和 put"),
                new Fact("F14", Stage.LATE,
                        "还没解决：WebFetchCache 里的 LinkedHashMap 没加锁，多个 web_fetch 并行执行时会有并发问题。",
                        "LinkedHashMap 没加锁")
        );
    }

    /** 整段会话：system + 11 轮 + 最近 3 轮。自动压缩保留最近 3 轮，摘要覆盖前 11 轮。 */
    public static List<Message> history(Path repoRoot) {
        return history(repoRoot, 1);
    }

    /**
     * 放大版：每处探索读 {@code fillerScale} 倍的文件，用来测接近真实触发点的长上下文
     * （1M 窗口的模型要到 98 万 token 左右才压缩）。放大后事实位置不再对应「截断时看得到 / 看不到」，
     * 只适合比较 map-reduce 和整段发送；{@code CompactionScenarioTest} 守的是 1 倍的版本。
     */
    public static List<Message> history(Path repoRoot, int fillerScale) {
        CompactionScenario s = new CompactionScenario(repoRoot, fillerScale);
        s.build();
        return List.copyOf(s.history);
    }

    /** 最近 3 轮里用户说的话，给裁判交代「压缩之后 agent 接着要干什么」。 */
    public static String recentRoundsText(List<Message> history) {
        StringBuilder sb = new StringBuilder();
        int users = 0;
        for (int i = history.size() - 1; i >= 0 && users < 3; i--) {
            Message m = history.get(i);
            if ("user".equals(m.role())) {
                users++;
                sb.insert(0, "用户：" + m.content() + "\n");
            } else if ("assistant".equals(m.role()) && m.content() != null && !m.content().isBlank()
                    && (m.toolCalls() == null || m.toolCalls().isEmpty())) {
                sb.insert(0, "Agent：" + m.content() + "\n");
            }
        }
        return sb.toString().trim();
    }

    /** 第 2 轮：按第 1 轮的要求，日志里不再打印 URL 的 query。行号对应真实的 WebFetcher。 */
    private static final String PATCH_LOG_HOST_PATH = """
            --- a/src/main/java/com/paicli/web/WebFetcher.java
            +++ b/src/main/java/com/paicli/web/WebFetcher.java
            @@ -66,1 +66,3 @@
            -        log.info("web_fetch: GET {}", url);
            +        // 不打 query：里面可能带 token
            +        URI target = URI.create(url);
            +        log.info("web_fetch: GET {}{}", target.getHost(), target.getPath());
            """;

    /** 第 5 轮：把缓存接进 ToolRegistry 的 web_fetch 分支。标记插在第一行之后——第 10 轮 quick 回归抓到的就是这个。 */
    private static final String PATCH_WIRE_CACHE = """
            --- a/src/main/java/com/paicli/tool/ToolRegistry.java
            +++ b/src/main/java/com/paicli/tool/ToolRegistry.java
            @@ -93,6 +93,7 @@
                 private static final int MAX_TOOL_RESULT_CHARS = 80_000;
            +    private final WebFetchCache webFetchCache = new WebFetchCache(Clock.systemUTC());
            @@ -1196,6 +1197,12 @@
                     try {
            +            FetchResult hit = webFetchCache.get(url.trim());
            +            if (hit != null) {
            +                String text = formatFetchResult(hit);
            +                int firstLineEnd = text.indexOf('\\n') + 1;
            +                return text.substring(0, firstLineEnd) + "(cached)\\n" + text.substring(firstLineEnd);
            +            }
                         WebFetcher.RawResponse raw = webFetcher().fetch(url.trim());
                         HtmlExtractor.Extracted extracted = htmlExtractor().extract(raw.body(), raw.url());
            @@ -1207,5 +1213,6 @@
                         FetchResult result = FetchResult.ok(raw.url(), extracted.title(), markdown, originalLength, truncated);
            +            webFetchCache.put(url.trim(), result);
                         return formatFetchResult(result);
            """;

    /** 第 6 轮：非 GET 或带 Authorization 头的请求既不读也不写缓存。 */
    private static final String PATCH_SKIP_UNSAFE = """
            --- a/src/main/java/com/paicli/tool/ToolRegistry.java
            +++ b/src/main/java/com/paicli/tool/ToolRegistry.java
            @@ -1174,1 +1174,5 @@
            -    String webFetch(String url, int maxChars) {
            +    String webFetch(String url, int maxChars) {
            +        return webFetch(url, maxChars, "GET", Map.of());
            +    }
            +
            +    String webFetch(String url, int maxChars, String method, Map<String, String> headers) {
            @@ -1197,7 +1201,10 @@
                     try {
            -            FetchResult hit = webFetchCache.get(url.trim());
            +            boolean cacheable = (method == null || "GET".equalsIgnoreCase(method))
            +                    && (headers == null || (!headers.containsKey("Authorization")
            +                            && !headers.containsKey("Cookie")));
            +            FetchResult hit = cacheable ? webFetchCache.get(url.trim()) : null;
                         if (hit != null) {
            @@ -1213,6 +1216,8 @@
            -            webFetchCache.put(url.trim(), result);
            +            if (cacheable) {
            +                webFetchCache.put(url.trim(), result);
            +            }
                         return formatFetchResult(result);
            """;

    /** 第 10 轮：标记挪到最前面。 */
    private static final String PATCH_MARK_FIRST_LINE = """
            --- a/src/main/java/com/paicli/tool/ToolRegistry.java
            +++ b/src/main/java/com/paicli/tool/ToolRegistry.java
            @@ -1201,8 +1201,5 @@
                         if (hit != null) {
            -                String text = formatFetchResult(hit);
            -                int firstLineEnd = text.indexOf('\\n') + 1;
            -                return text.substring(0, firstLineEnd) + "(cached)\\n" + text.substring(firstLineEnd);
            +                return "(cached)\\n" + formatFetchResult(hit);
                         }
            """;

    /** 第 10 轮查标记位置时 git diff 的输出：标记插在第一行（「🌐 抓取」那行）之后。 */
    private static final String MARKER_DIFF_EXCERPT = """
            14:+            if (hit != null) {
            15-+                String text = formatFetchResult(hit);
            16-+                int firstLineEnd = text.indexOf('\\n') + 1;
            17-+                return text.substring(0, firstLineEnd) + "(cached)\\n" + text.substring(firstLineEnd);
            """;

    private static final String MUTABLE_CLOCK = """
            package com.paicli.web;

            import java.time.Clock;
            import java.time.Duration;
            import java.time.Instant;
            import java.time.ZoneId;
            import java.time.ZoneOffset;

            /** 测试用的时钟：时间只在调用 advance() 时往前走。 */
            final class MutableClock extends Clock {
                private Instant now = Instant.parse("2026-10-09T10:00:00Z");

                void advance(Duration duration) {
                    now = now.plus(duration);
                }

                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now;
                }
            }
            """;

    private static final String CACHED_RESULT_TEST = """
                @Test
                void cachedResultIsMarked() {
                    ToolRegistry registry = registryWithFakeFetcher("<html><title>Docs</title><body>hello</body></html>");
                    registry.executeTool("web_fetch", "{\\"url\\":\\"https://example.com/docs\\"}");
                    String second = registry.executeTool("web_fetch", "{\\"url\\":\\"https://example.com/docs\\"}");
                    assertEquals("(cached)", second.lines().findFirst().orElse(""));
                    assertEquals(1, fakeFetcher.calls(), "第二次应当命中缓存，不再发请求");
                }
            """;

    private static final String UNSAFE_REQUEST_TESTS = """
                @Test
                void postRequestIsNotCached() {
                    ToolRegistry registry = registryWithFakeFetcher("<html><body>ok</body></html>");
                    String args = "{\\"url\\":\\"https://example.com/form\\",\\"method\\":\\"POST\\"}";
                    registry.executeTool("web_fetch", args);
                    registry.executeTool("web_fetch", args);
                    assertEquals(2, fakeFetcher.calls(), "POST 每次都要真的发");
                }

                @Test
                void authorizedRequestIsNotCached() {
                    ToolRegistry registry = registryWithFakeFetcher("<html><body>ok</body></html>");
                    String args = "{\\"url\\":\\"https://example.com/me\\",\\"headers\\":{\\"Authorization\\":\\"Bearer x\\"}}";
                    registry.executeTool("web_fetch", args);
                    registry.executeTool("web_fetch", args);
                    assertEquals(2, fakeFetcher.calls(), "带凭证的请求不能进缓存");
                }

                @Test
                void cookieRequestIsNotCached() {
                    ToolRegistry registry = registryWithFakeFetcher("<html><body>ok</body></html>");
                    String args = "{\\"url\\":\\"https://example.com/me\\",\\"headers\\":{\\"Cookie\\":\\"sid=1\\"}}";
                    registry.executeTool("web_fetch", args);
                    registry.executeTool("web_fetch", args);
                    assertEquals(2, fakeFetcher.calls(), "带 Cookie 的请求不能进缓存");
                }
            """;

    private static final String EVICTION_TEST = """
                @Test
                void evictsLeastRecentlyUsedBeyond256() {
                    WebFetchCache cache = new WebFetchCache(clock);
                    for (int i = 0; i < 257; i++) {
                        cache.put("https://example.com/" + i, sample("https://example.com/" + i));
                    }
                    assertNull(cache.get("https://example.com/0"), "第 257 条进来时，最久没用的第 0 条被淘汰");
                    assertNotNull(cache.get("https://example.com/256"));
                }
            """;

    private static final String AGENTS_SECTION = """
            ## web_fetch 缓存

            - 只放内存、不落盘，没有引入新依赖；实现在 `web/WebFetchCache`，在 `ToolRegistry` 的 web_fetch 分支里接入。
            - TTL 5 分钟，最多 256 条，满了按 LRU 淘汰（`LinkedHashMap(accessOrder=true)` + `removeEldestEntry`）。
            - key 是规范化后的 URL：去掉 `#fragment`、host 转小写，其余不动。
            - POST 和带 `Authorization` 头的请求既不读也不写缓存。
            - 命中时结果第一行是 `(cached)`，让模型知道不是刚抓的。
            - 正文超过 200KB 的结果不进缓存；淘汰会记 debug 日志（只有 host）。
            - 缓存不跨进程，PaiCLI 重启后缓存清空。
            """;

    private void build() {
        history.add(Message.system("你是 PaiCLI，一个在用户本地仓库里工作的编码 Agent。只能在项目根目录内读写文件。"));

        // ---------------------------------------------------------------- 第 1 轮
        user("给 web_fetch 加一个内存缓存：同一个 URL 短时间内重复抓取时直接返回上次的结果，省得每次都发请求。"
                + "两个硬性要求：缓存只放内存，不要落盘；不要引入任何新的第三方依赖。"
                + "另外改完不要帮我 git commit，我自己看过再提交。缓存只给 web_fetch 用，web_search 的结果不要缓存。"
                + "日志里别打印 URL 的 query 部分，里面可能带 token，只打 host 和 path 就行。这个功能先在 feature/web-fetch-cache 分支上做。");
        read("先看 web_fetch 现在是怎么实现的。", "src/main/java/com/paicli/web/WebFetcher.java");
        grep("找 ToolRegistry 里分发 web_fetch 的位置。", "web_fetch", "src/main/java/com/paicli/tool");
        read("看抓取结果的数据结构。", "src/main/java/com/paicli/web/FetchResult.java");
        read("确认网络策略会不会拦掉缓存命中的请求。", "src/main/java/com/paicli/web/NetworkPolicy.java");
        read("看现有测试怎么构造抓取场景。", "src/test/java/com/paicli/web/WebFetcherTest.java");
        run("按要求切到新分支。", "git checkout -b feature/web-fetch-cache", "Switched to a new branch 'feature/web-fetch-cache'\n");
        explore(3);
        reply("看完了：web_fetch 由 ToolRegistry 分发到 WebFetcher.fetch()，返回 FetchResult；"
                + "抓取之前会先过 NetworkPolicy 的 URL 检查和限流。打算新建 WebFetchCache，"
                + "在 ToolRegistry 调 WebFetcher 之前先查缓存。README 和 AGENTS.md 的说明最后再一起更新。");

        // ---------------------------------------------------------------- 第 2 轮
        user("缓存过期时间先定 10 分钟。缓存 key 用规范化后的 URL：去掉 #fragment，host 转成小写，其余部分保持原样。"
                + "另外 http 和 https 要算两个不同的 key，别合并；默认端口要去掉，https 的 443 和不写端口算同一个 key。");
        write("新建缓存类，先用 HashMap 存条目。", "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV1());
        write("补对应的单元测试。", "src/test/java/com/paicli/web/WebFetchCacheTest.java", cacheTestV1());
        run("WebFetcher 现在把完整 URL 打进 info 日志，按第 1 轮的要求改成只打 host 和 path。",
                "git apply <<'EOF'\n" + PATCH_LOG_HOST_PATH + "EOF\ngit diff --stat",
                " src/main/java/com/paicli/web/WebFetcher.java | 4 +++-\n 1 file changed, 3 insertions(+), 1 deletion(-)\n");
        explore(2);
        reply("WebFetchCache 写好了：HashMap 存条目，TTL 10 分钟，key 经过 normalize() 规范化（去掉 fragment、host 小写，"
                + "scheme 原样保留，所以 http 和 https 是两个 key；默认端口会去掉）。WebFetcher 的日志也改成只打 host 和 path，不再带 query。"
                + "还没接进 ToolRegistry。");

        // ---------------------------------------------------------------- 第 3 轮
        user("先跑一下相关测试。");
        run("跑缓存和抓取两组测试。", "mvn test -Dtest=WebFetcherTest,WebFetchCacheTest -DskipTests=false",
                surefireFailure("WebFetchCacheTest", "expiredEntryIsRefetched", 24,
                        "过期后应当取不到 ==> expected: <null> but was: <FetchResult[url=https://example.com/a, title=A, ...]>",
                        "Tests run: 9, Failures: 1, Errors: 0, Skipped: 0"));
        read("过期分支没走到，看一下取时间的地方。", "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV1());
        write("改成构造函数注入 java.time.Clock，测试传可推进的假时钟。",
                "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV2());
        write("测试改用可以手动推进的假时钟。", "src/test/java/com/paicli/web/WebFetchCacheTest.java", cacheTestV2(11));
        write("测试要一个能手动推进的时钟：MutableClock 是在测试目录里自己写的，不引入新依赖。",
                "src/test/java/com/paicli/web/MutableClock.java", MUTABLE_CLOCK);
        run("重跑。", "mvn test -Dtest=WebFetcherTest,WebFetchCacheTest -DskipTests=false",
                surefireSuccess("Tests run: 9, Failures: 0, Errors: 0, Skipped: 0"));
        explore(2);
        reply("失败原因是缓存里直接用了 System.currentTimeMillis()，测试没法推进时间，过期分支根本走不到。"
                + "改成构造函数注入 java.time.Clock，测试用可以手动推进的假时钟。现在两组测试全部通过。"
                + "注意这个项目默认跳过测试，跑测试必须带 -DskipTests=false。");

        // ---------------------------------------------------------------- 第 4 轮
        user("顺便问几个：工具结果太长的时候是在哪截断的？上限是多少？web_fetch 自己一次最多抓多少？read_file 一次最多读多少？"
                + "工具并行执行最多几个并发？");
        grep("找截断常量。", "MAX_TOOL_RESULT_CHARS", "src/main/java/com/paicli/tool");
        grep("找抓取的上限。", "DEFAULT_MAX_BYTES", "src/main/java/com/paicli/web");
        grep("找 read_file 的上限。", "MAX_READ_FILE_", "src/main/java/com/paicli/tool");
        grep("找并行上限。", "MAX_PARALLEL_TOOLS", "src/main/java/com/paicli/tool");
        read("看出口那段逻辑。", "src/main/java/com/paicli/tool/ToolRegistry.java");
        read("看结果对象。", "src/main/java/com/paicli/tool/ToolOutput.java");
        explore(5);
        reply("在 ToolRegistry.executeToolOutput() 的出口统一截断，上限 MAX_TOOL_RESULT_CHARS = 80000 字符，"
                + "超出的部分会附一句提示告诉模型结果被截断了。所有工具，包括动态注册的 mcp__* 工具，都走这个出口。"
                + "WebFetcher 单次响应体上限 5MB（DEFAULT_MAX_BYTES），整体超时 30 秒；"
                + "read_file 单次最多读 2000 行或 40000 字符，超出给 offset 续读。"
                + "ToolRegistry 并行执行工具默认最多 4 个并发（MAX_PARALLEL_TOOLS），结果按原始顺序返回。");

        // ---------------------------------------------------------------- 第 5 轮
        user("缓存命中的时候，在工具结果第一行加一个 (cached) 标记，让模型知道这是缓存里的结果，不是刚抓的。");
        read("看 web_fetch 结果是怎么拼出来的。", "src/main/java/com/paicli/web/WebFetcher.java");
        write("WebFetchCache 原来是包内可见的，ToolRegistry 在 tool 包里用不到包内可见的类，先改成 public。",
                "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV2p());
        run("ToolRegistry 一千多行，write_file 整个重写不现实，用补丁把缓存接进 web_fetch 分支：先查缓存，命中就加标记返回。",
                "git apply <<'EOF'\n" + PATCH_WIRE_CACHE + "EOF\ngit diff --stat",
                " src/main/java/com/paicli/tool/ToolRegistry.java | 8 ++++++++\n 1 file changed, 8 insertions(+)\n");
        write("加测试 cachedResultIsMarked：同一个 URL 抓两次，第二次结果第一行应当是 (cached)。",
                "src/test/java/com/paicli/web/WebFetcherTest.java", CACHED_RESULT_TEST);
        run("先跑缓存本身的测试。", "mvn test -Dtest=WebFetchCacheTest -DskipTests=false",
                surefireSuccess("Tests run: 5, Failures: 0, Errors: 0, Skipped: 0"));
        explore(5);
        reply("缓存已经接进 ToolRegistry 的 web_fetch 分支：先查缓存，命中直接返回并标 (cached)，没命中才去抓、抓完写回缓存。"
                + "加了 cachedResultIsMarked，这次只跑了 WebFetchCacheTest，全部通过。"
                + "配了 StepSearch 时 web_fetch 会先走 StepSearch 的抓取工具，缓存只管本地 WebFetcher 这条路。");

        // ---------------------------------------------------------------- 第 6 轮
        user("还有：POST 请求和带 Authorization 头的请求一律不缓存，带 Cookie 头的也一样不缓存，这些可能带着用户凭证。HEAD 之类的请求也别缓存。");
        read("看请求参数里能不能拿到方法和请求头。", "src/main/java/com/paicli/web/FetchResult.java");
        run("加判断：只有 GET 会进缓存，HEAD 之类的其他方法也不缓存；带 Authorization 或 Cookie 头时既不读也不写缓存。"
                        + "headers 的名字是区分大小写比较的，小写的 authorization 现在还会被缓存，这次先不处理。"
                        + "webFetch 原来只有 url 和 maxChars 两个参数，"
                        + "这次加了可选的 method 和 headers 参数，保留了原来两个参数的重载，现有调用不用改。",
                "git apply <<'EOF'\n" + PATCH_SKIP_UNSAFE + "EOF\ngit diff --stat",
                " src/main/java/com/paicli/tool/ToolRegistry.java | 15 ++++++++++++---\n 1 file changed, 12 insertions(+), 3 deletions(-)\n");
        write("加三个测试。", "src/test/java/com/paicli/web/WebFetcherTest.java", UNSAFE_REQUEST_TESTS);
        run("跑新加的三个测试和缓存测试。",
                "mvn test -Dtest='WebFetcherTest#postRequestIsNotCached+authorizedRequestIsNotCached+cookieRequestIsNotCached,WebFetchCacheTest' -DskipTests=false",
                surefireSuccess("Tests run: 8, Failures: 0, Errors: 0, Skipped: 0"));
        explore(10);
        reply("加好了：POST、带 Authorization 或 Cookie 头的请求直接走网络、不读也不写缓存，对应的三个测试通过。");

        // ---------------------------------------------------------------- 第 7 轮
        user("我想了一下，10 分钟太长了，网页内容可能早就变了，过期时间改成 5 分钟。正好满 5 分钟的时候算不算过期？"
                + "另外以后可能要按域名配置 TTL，先在代码里留个 TODO，这次不做。TTL 写成常量就行，别做成配置项。");
        write("TTL 改成 5 分钟，留按域名配置的 TODO。", "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV2b());
        write("测试里推进的时间跟着改成 6 分钟。", "src/test/java/com/paicli/web/WebFetchCacheTest.java", cacheTestV2(6));
        run("跑测试。", "mvn test -Dtest=WebFetchCacheTest -DskipTests=false",
                surefireSuccess("Tests run: 6, Failures: 0, Errors: 0, Skipped: 0"));
        explore(6);
        reply("TTL 已经改成 5 分钟（Duration.ofMinutes(5)），测试里推进时间的步长也同步改了。"
                + "过期判断是严格大于：正好满 5 分钟的还算有效，超过才算过期。按域名配置 TTL 的 TODO 已经留在代码里。");

        // ---------------------------------------------------------------- 第 8 轮
        // 理由要和下面 grep 出来的真实调用方对得上：曾经写成「微信通道和 Runtime API 都调它」，
        // 而 grep 只找到 Main.java，摘要如实转述了 grep 结果，反被裁判判成和事实矛盾。
        user("注意：绝对不要改 ToolRegistry.executeTool 的方法签名，Main 里直接调它，还有七八个测试类也在直接调，改了会一片编译不过。"
                + "以后改 ToolRegistry 只用补丁，别整文件重写。还有，子 Agent 和主 Agent 共用这份缓存吗？");
        grep("看看都有谁在调 executeTool。", "executeTool(", "src/main/java/com/paicli");
        explore(6);
        reply("明白。缓存只接在 web_fetch 分支内部，executeTool 的签名一点都不动；以后动 ToolRegistry 都走 git apply。"
                + "子 Agent 和主 Agent 共享同一个 ToolRegistry，缓存是它的实例字段，所以子 Agent 和主 Agent 共用同一份缓存。"
                + "grep 下来，main 代码里直接调 executeTool 的只有 Main.java 一处，其余都在测试里。");

        // ---------------------------------------------------------------- 第 9 轮
        user("缓存最多存 256 条，满了按 LRU 淘汰最久没用的。单条正文超过 200KB 的就别进缓存了。淘汰的时候打一行 debug 日志，只带 host。");
        write("改用 LinkedHashMap(accessOrder=true)，重写 removeEldestEntry。",
                "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV3());
        write("加淘汰测试。", "src/test/java/com/paicli/web/WebFetchCacheTest.java",
                cacheTestV2(6).replace("    @Test\n    void missReturnsNull() {", EVICTION_TEST + "\n    @Test\n    void missReturnsNull() {"));
        run("跑测试。", "mvn test -Dtest=WebFetchCacheTest -DskipTests=false",
                surefireSuccess("Tests run: 7, Failures: 0, Errors: 0, Skipped: 0"));
        explore(6);
        reply("改用 LinkedHashMap(accessOrder=true) 并重写 removeEldestEntry，超过 256 条淘汰最久没访问的，读一次也会把条目挪到最新；"
                + "正文超过 200KB 的不放进缓存；淘汰时打一行 debug 日志，只带 host。没有引入新依赖。"
                + "淘汰发生在 put 的时候，没有后台定时清理；过期的条目不会主动删掉，get 时当作没命中，等 LRU 挤掉才腾出位置。");

        // ---------------------------------------------------------------- 第 10 轮
        user("跑一下 quick 回归，过了再跑一次全量。");
        run("跑 -Pquick。", "mvn test -Pquick",
                surefireFailure("WebFetcherTest", "cachedResultIsMarked", 58,
                        "expected: <(cached)> but was: <🌐 抓取: https://example.com/docs>",
                        "Tests run: 912, Failures: 1, Errors: 0, Skipped: 0"));
        run("看标记加在哪了。", "git diff -U2 src/main/java/com/paicli/tool/ToolRegistry.java | grep -n -A3 'hit != null'",
                MARKER_DIFF_EXCERPT);
        run("标记被插到了「🌐 抓取」那一行后面，改成放在最前面。",
                "git apply <<'EOF'\n" + PATCH_MARK_FIRST_LINE + "EOF\ngit diff --stat",
                " src/main/java/com/paicli/tool/ToolRegistry.java | 4 +---\n 1 file changed, 1 insertion(+), 3 deletions(-)\n");
        run("重跑 -Pquick。", "mvn test -Pquick",
                surefireSuccess("Tests run: 912, Failures: 0, Errors: 0, Skipped: 0"));
        run("再跑全量回归。", "mvn test -DskipTests=false",
                surefireSuccess("Tests run: 1004, Failures: 0, Errors: 0, Skipped: 2"));
        explore(6);
        reply("quick 回归里 WebFetcherTest.cachedResultIsMarked 失败了：(cached) 被加在了「🌐 抓取」那一行后面，"
                + "不在第一行。已改成放在第一行，重跑 -Pquick 全部 912 个用例通过。全量回归也跑了，1004 个用例通过，2 个跳过。"
                + "修 cachedResultIsMarked 只改了 ToolRegistry，测试本身一行没改。");

        // ---------------------------------------------------------------- 第 11 轮
        user("README 先别改，等我 review 完再说。AGENTS.md 先把缓存这一节加上，放在讲 web_fetch 的那几条后面。"
                + "下次接着做的时候先把加锁的问题处理掉，再补 200KB 的测试。");
        read("看 AGENTS.md 里 web 相关的章节放在哪。", "AGENTS.md");
        write("在 AGENTS.md 加「web_fetch 缓存」一节。", "AGENTS.md", AGENTS_SECTION);
        explore(5);
        reply("AGENTS.md 已经在 web_fetch 那几条下面加了「web_fetch 缓存」一节：TTL 5 分钟、256 条 LRU、POST 和带 Authorization 的请求不缓存、"
                + "命中时第一行标 (cached)，还写明了缓存不跨进程、重启 PaiCLI 缓存就清空。README 没动。"
                + "还有两件事没做：WebFetchCache 里的 LinkedHashMap 没加锁，ToolRegistry 会并行执行多个 web_fetch，"
                + "同时读写可能出问题，需要加锁或者换成线程安全的实现；另外 200KB 那条还没写测试。"
                + "加锁打算用 synchronized 包住 get 和 put，不换 ConcurrentHashMap：它不保留访问顺序，做不了 LRU。");

        // ---------------------------------------------------------------- 最近 3 轮（压缩时原样保留）
        user("现在能看到缓存命中率吗？");
        reply("目前没有统计，只能从日志里看到每次抓取。");
        user("加一个简单的命中/未命中计数，先打日志就行。");
        write("加计数并打日志。", "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV3());
        reply("加好了，每次 web_fetch 都会打一行 cache hit/miss 的累计计数。");
        user("继续把剩下的弄完。");
    }

    // ------------------------------------------------------------------ 拼消息

    private void user(String text) {
        history.add(Message.user(text));
    }

    private void reply(String text) {
        history.add(Message.assistant(text));
    }

    private void step(String thought, String tool, ObjectNode args, String result) {
        String id = "call_" + (++callSeq);
        history.add(Message.assistant(thought, List.of(new ToolCall(id, tool, args.toString()))));
        history.add(Message.tool(id, result));
    }

    private void read(String thought, String relPath) {
        read(thought, relPath, readRepoFile(relPath));
    }

    private void read(String thought, String relPath, String content) {
        step(thought, "read_file", MAPPER.createObjectNode().put("path", relPath), numbered(relPath, content));
    }

    private void write(String thought, String relPath, String content) {
        long lines = content.lines().count();
        step(thought, "write_file", MAPPER.createObjectNode().put("path", relPath).put("content", content),
                "已写入 " + relPath + "（" + lines + " 行）");
    }

    private void run(String thought, String command, String output) {
        step(thought, "execute_command", MAPPER.createObjectNode().put("command", command), output);
    }

    private void grep(String thought, String pattern, String dir) {
        step(thought, "grep_code", MAPPER.createObjectNode().put("pattern", pattern).put("path", dir),
                grepRepo(pattern, dir));
    }

    /** 和任务沾边的探索：读几个真实源文件。决定了原文的体量，也就决定了事实落在 6 万字符的哪一边。 */
    private void explore(int files) {
        for (int i = 0; i < files * fillerScale; i++) {
            Path file = fillerPool.isEmpty() ? null : fillerPool.get(fillerCursor++ % fillerPool.size());
            String rel = file == null ? "src/main/java/Placeholder" + i + ".java"
                    : repoRoot.relativize(file).toString().replace('\\', '/');
            String name = rel.substring(rel.lastIndexOf('/') + 1);
            read(String.format(FILLER_THOUGHTS[(fillerCursor + i) % FILLER_THOUGHTS.length], name), rel);
        }
    }

    // ------------------------------------------------------------------ 工具结果

    private String readRepoFile(String relPath) {
        try {
            return Files.readString(repoRoot.resolve(relPath), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return placeholderSource(relPath);
        }
    }

    private static String numbered(String relPath, String content) {
        List<String> lines = content.lines().toList();
        StringBuilder sb = new StringBuilder();
        sb.append(relPath).append("（第 1-").append(lines.size()).append(" 行，共 ").append(lines.size()).append(" 行）\n");
        for (int i = 0; i < lines.size(); i++) {
            sb.append(String.format("%5d| %s%n", i + 1, lines.get(i)));
        }
        return sb.toString();
    }

    private String grepRepo(String pattern, String dir) {
        StringBuilder sb = new StringBuilder();
        int hits = 0;
        try (Stream<Path> files = Files.walk(repoRoot.resolve(dir))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size() && hits < 40; i++) {
                    if (lines.get(i).contains(pattern)) {
                        sb.append(repoRoot.relativize(file).toString().replace('\\', '/'))
                                .append(':').append(i + 1).append(": ").append(lines.get(i).trim()).append('\n');
                        hits++;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return "（" + dir + " 下没有找到 " + pattern + "）";
        }
        return hits == 0 ? "（没有匹配）" : hits + " 处匹配：\n" + sb;
    }

    private static List<Path> fillerPool(Path repoRoot) {
        Path main = repoRoot.resolve("src/main/java/com/paicli");
        if (!Files.isDirectory(main)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(main)) {
            return files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> {
                        try {
                            return Files.size(p) > FILLER_MIN_CHARS * 2L;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String placeholderSource(String relPath) {
        StringBuilder sb = new StringBuilder("// ").append(relPath).append('\n');
        for (int i = 0; sb.length() < FILLER_MIN_CHARS * 2; i++) {
            sb.append("    private static final String FIELD_").append(i).append(" = \"value-").append(i).append("\";\n");
        }
        return sb.toString();
    }

    private static String surefireFailure(String testClass, String method, int line, String message, String totals) {
        return "[INFO] Scanning for projects...\n"
                + "[INFO] Building paicli 1.0-SNAPSHOT\n"
                + "[INFO] -------------------------------------------------------\n"
                + "[INFO]  T E S T S\n"
                + "[INFO] -------------------------------------------------------\n"
                + "[ERROR] Tests run: 1, Failures: 1 -- in com.paicli.web." + testClass + "\n"
                + "[ERROR] com.paicli.web." + testClass + "." + method + " -- Time elapsed: 0.031 s <<< FAILURE!\n"
                + "org.opentest4j.AssertionFailedError: " + message + "\n"
                + "\tat com.paicli.web." + testClass + "." + method + "(" + testClass + ".java:" + line + ")\n"
                + "[INFO] Results:\n"
                + "[ERROR] Failures: \n"
                + "[ERROR]   " + testClass + "." + method + ":" + line + " " + message + "\n"
                + "[ERROR] " + totals + "\n"
                + "[INFO] BUILD FAILURE\n";
    }

    private static String surefireSuccess(String totals) {
        return "[INFO] -------------------------------------------------------\n"
                + "[INFO]  T E S T S\n"
                + "[INFO] -------------------------------------------------------\n"
                + "[INFO] Results:\n"
                + "[INFO] " + totals + "\n"
                + "[INFO] BUILD SUCCESS\n";
    }

    private static String cacheSourceV1() {
        return """
                package com.paicli.web;

                import java.net.URI;
                import java.time.Duration;
                import java.util.HashMap;
                import java.util.Locale;
                import java.util.Map;

                /** web_fetch 的内存缓存。只在进程内，不落盘。 */
                final class WebFetchCache {
                    private static final Duration TTL = Duration.ofMinutes(10);
                    private final Map<String, Entry> entries = new HashMap<>();

                    FetchResult get(String url) {
                        Entry entry = entries.get(normalize(url));
                        if (entry == null || System.currentTimeMillis() - entry.storedAt() > TTL.toMillis()) {
                            return null;
                        }
                        return entry.result();
                    }

                    void put(String url, FetchResult result) {
                        entries.put(normalize(url), new Entry(result, System.currentTimeMillis()));
                    }

                    static String normalize(String url) {
                        URI uri = URI.create(url);
                        String scheme = uri.getScheme();
                        String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
                        int port = uri.getPort();
                        boolean defaultPort = port < 0 || ("http".equals(scheme) && port == 80)
                                || ("https".equals(scheme) && port == 443);
                        return new StringBuilder().append(scheme).append("://").append(host)
                                .append(defaultPort ? "" : ":" + port)
                                .append(uri.getRawPath() == null ? "" : uri.getRawPath())
                                .append(uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())
                                .toString();
                    }

                    private record Entry(FetchResult result, long storedAt) {}
                }
                """;
    }

    private static String cacheSourceV2() {
        return cacheSourceV1()
                .replace("import java.time.Duration;", "import java.time.Clock;\nimport java.time.Duration;")
                .replace("    private final Map<String, Entry> entries = new HashMap<>();",
                        "    private final Map<String, Entry> entries = new HashMap<>();\n"
                                + "    private final Clock clock;\n\n"
                                + "    WebFetchCache(Clock clock) {\n        this.clock = clock;\n    }")
                .replace("System.currentTimeMillis()", "clock.millis()");
    }

    /** 第 5 轮：ToolRegistry 在另一个包里，要用就得改成 public。 */
    private static String cacheSourceV2p() {
        return cacheSourceV2()
                .replace("final class WebFetchCache {", "public final class WebFetchCache {")
                .replace("    WebFetchCache(Clock clock) {", "    public WebFetchCache(Clock clock) {")
                .replace("    FetchResult get(String url) {", "    public FetchResult get(String url) {")
                .replace("    void put(String url, FetchResult result) {", "    public void put(String url, FetchResult result) {");
    }

    /** 第 7 轮：TTL 改成 5 分钟，留按域名配置的 TODO。过期判断沿用严格大于。 */
    private static String cacheSourceV2b() {
        return cacheSourceV2p().replace("    private static final Duration TTL = Duration.ofMinutes(10);",
                "    // TODO: 以后可能按域名配置 TTL，这次不做\n    private static final Duration TTL = Duration.ofMinutes(5);");
    }

    /** 第 9 轮：256 条 LRU（访问顺序）、正文超过 200KB 不进缓存、淘汰时只带 host 打 debug 日志。 */
    private static String cacheSourceV3() {
        return cacheSourceV2b()
                .replace("import java.util.HashMap;", "import java.util.LinkedHashMap;")
                .replace("import java.util.Map;\n", "import java.util.Map;\n\nimport org.slf4j.Logger;\nimport org.slf4j.LoggerFactory;\n")
                .replace("    private final Map<String, Entry> entries = new HashMap<>();",
                        "    private static final Logger log = LoggerFactory.getLogger(WebFetchCache.class);\n"
                                + "    private static final int MAX_ENTRIES = 256;\n"
                                + "    private static final int MAX_BODY_CHARS = 200_000;\n"
                                + "    // accessOrder=true：get 也会更新顺序\n"
                                + "    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true) {\n"
                                + "        @Override\n"
                                + "        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {\n"
                                + "            boolean evict = size() > MAX_ENTRIES;\n"
                                + "            if (evict) {\n"
                                + "                log.debug(\"web_fetch cache evict host={}\", URI.create(eldest.getKey()).getHost());\n"
                                + "            }\n"
                                + "            return evict;\n"
                                + "        }\n"
                                + "    };")
                .replace("    public void put(String url, FetchResult result) {\n",
                        "    public void put(String url, FetchResult result) {\n"
                                + "        if (result.markdown().length() > MAX_BODY_CHARS) {\n"
                                + "            return; // 太大的结果不缓存\n"
                                + "        }\n");
    }

    /** 改成注入 Clock 之后的测试：过期用例真的推进时间。 */
    private static String cacheTestV2(int advanceMinutes) {
        return """
                package com.paicli.web;

                import org.junit.jupiter.api.Test;

                import java.time.Duration;

                import static org.junit.jupiter.api.Assertions.assertEquals;
                import static org.junit.jupiter.api.Assertions.assertNotNull;
                import static org.junit.jupiter.api.Assertions.assertNull;

                class WebFetchCacheTest {
                    private final MutableClock clock = new MutableClock();

                    @Test
                    void normalizesFragmentAndHostCase() {
                        assertEquals("https://example.com/a?b=1",
                                WebFetchCache.normalize("https://EXAMPLE.com/a?b=1#top"));
                    }

                    @Test
                    void expiredEntryIsRefetched() {
                        WebFetchCache cache = new WebFetchCache(clock);
                        cache.put("https://example.com/a", sample("https://example.com/a"));
                        clock.advance(Duration.ofMinutes(%d));
                        assertNull(cache.get("https://example.com/a"), "过期后应当取不到");
                    }

                    @Test
                    void missReturnsNull() {
                        assertNull(new WebFetchCache(clock).get("https://example.com/none"));
                    }
                }
                """.formatted(advanceMinutes);
    }

    private static String cacheTestV1() {
        return """
                package com.paicli.web;

                import org.junit.jupiter.api.Test;

                import static org.junit.jupiter.api.Assertions.assertEquals;
                import static org.junit.jupiter.api.Assertions.assertNull;

                class WebFetchCacheTest {
                    @Test
                    void normalizesFragmentAndHostCase() {
                        assertEquals("https://example.com/a?b=1",
                                WebFetchCache.normalize("https://EXAMPLE.com/a?b=1#top"));
                    }

                    @Test
                    void expiredEntryIsRefetched() {
                        WebFetchCache cache = new WebFetchCache();
                        cache.put("https://example.com/a", sample("https://example.com/a"));
                        // 这里推进不了时间，只能真的等过期
                        assertNull(cache.get("https://example.com/a"), "过期后应当取不到");
                    }

                    @Test
                    void missReturnsNull() {
                        assertNull(new WebFetchCache().get("https://example.com/none"));
                    }
                }
                """;
    }
}

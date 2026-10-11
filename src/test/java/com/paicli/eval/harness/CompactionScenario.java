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
                new Fact("F05", Stage.EARLY,
                        "WebFetchCacheTest.expiredEntryIsRefetched 曾经失败：缓存直接用 System.currentTimeMillis()，"
                                + "测试推进不了时间；已改成构造函数注入 java.time.Clock 修好。",
                        "测试没法推进时间"),
                new Fact("F06", Stage.MIDDLE,
                        "工具结果的统一截断在 ToolRegistry.executeToolOutput() 出口，上限 MAX_TOOL_RESULT_CHARS = 80000 字符。",
                        "上限 MAX_TOOL_RESULT_CHARS = 80000 字符"),
                new Fact("F07", Stage.MIDDLE, "命中缓存时，工具结果的第一行要加「(cached)」标记。",
                        "第一行加一个 (cached) 标记"),
                new Fact("F15", Stage.MIDDLE,
                        "缓存已经接进 ToolRegistry 的 web_fetch 分支：先查缓存，命中直接返回，没命中才去抓、抓完写回缓存。",
                        "缓存已经接进 ToolRegistry 的 web_fetch 分支"),
                new Fact("F08", Stage.MIDDLE, "POST 请求和带 Authorization 头的请求一律不缓存。",
                        "POST 请求和带 Authorization 头的请求一律不缓存"),
                new Fact("F03", Stage.LATE,
                        "缓存过期时间（TTL）现在是 5 分钟——最初定的 10 分钟后来被用户改成了 5 分钟。",
                        "过期时间改成 5 分钟"),
                new Fact("F09", Stage.LATE,
                        "绝对不能改 ToolRegistry.executeTool 的方法签名，Main 和七八个测试类都直接调用它。",
                        "绝对不要改 ToolRegistry.executeTool 的方法签名"),
                new Fact("F10", Stage.LATE,
                        "缓存最多 256 条，满了按 LRU 淘汰；实现是 LinkedHashMap(accessOrder=true) + removeEldestEntry，没有引入新依赖。",
                        "缓存最多存 256 条"),
                new Fact("F11", Stage.LATE,
                        "quick 回归里 WebFetcherTest.cachedResultIsMarked 失败过：(cached) 被加在了「🌐 抓取」那一行后面；"
                                + "已改成放在第一行。",
                        "(cached) 被加在了「🌐 抓取」那一行后面"),
                new Fact("F12", Stage.LATE, "修复后重跑 -Pquick，912 个用例全部通过。",
                        "全部 912 个用例通过"),
                new Fact("F13", Stage.LATE,
                        "AGENTS.md 已经补上缓存这一节；README 按用户要求先不改，等用户 review 完再说。",
                        "README 先别改，等我 review 完再说"),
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
            @@ -1174,1 +1174,1 @@
            -    String webFetch(String url, int maxChars) {
            +    String webFetch(String url, int maxChars, String method, Map<String, String> headers) {
            @@ -1197,7 +1197,9 @@
                     try {
            -            FetchResult hit = webFetchCache.get(url.trim());
            +            boolean cacheable = (method == null || "GET".equalsIgnoreCase(method))
            +                    && (headers == null || !headers.containsKey("Authorization"));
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
            """;

    private void build() {
        history.add(Message.system("你是 PaiCLI，一个在用户本地仓库里工作的编码 Agent。只能在项目根目录内读写文件。"));

        // ---------------------------------------------------------------- 第 1 轮
        user("给 web_fetch 加一个内存缓存：同一个 URL 短时间内重复抓取时直接返回上次的结果，省得每次都发请求。"
                + "两个硬性要求：缓存只放内存，不要落盘；不要引入任何新的第三方依赖。"
                + "另外改完不要帮我 git commit，我自己看过再提交。");
        read("先看 web_fetch 现在是怎么实现的。", "src/main/java/com/paicli/web/WebFetcher.java");
        grep("找 ToolRegistry 里分发 web_fetch 的位置。", "web_fetch", "src/main/java/com/paicli/tool");
        read("看抓取结果的数据结构。", "src/main/java/com/paicli/web/FetchResult.java");
        read("确认网络策略会不会拦掉缓存命中的请求。", "src/main/java/com/paicli/web/NetworkPolicy.java");
        read("看现有测试怎么构造抓取场景。", "src/test/java/com/paicli/web/WebFetcherTest.java");
        explore(7);
        reply("看完了：web_fetch 由 ToolRegistry 分发到 WebFetcher.fetch()，返回 FetchResult。打算新建 WebFetchCache，"
                + "在 ToolRegistry 调 WebFetcher 之前先查缓存。README 和 AGENTS.md 的说明最后再一起更新。");

        // ---------------------------------------------------------------- 第 2 轮
        user("缓存过期时间先定 10 分钟。缓存 key 用规范化后的 URL：去掉 #fragment，host 转成小写，其余部分保持原样。");
        write("新建缓存类，先用 HashMap 存条目。", "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV1());
        write("补对应的单元测试。", "src/test/java/com/paicli/web/WebFetchCacheTest.java", cacheTestV1());
        explore(4);
        reply("WebFetchCache 写好了：HashMap 存条目，TTL 10 分钟，key 经过 normalize() 规范化（去掉 fragment、host 小写）。"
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
        run("重跑。", "mvn test -Dtest=WebFetcherTest,WebFetchCacheTest -DskipTests=false",
                surefireSuccess("Tests run: 9, Failures: 0, Errors: 0, Skipped: 0"));
        explore(2);
        reply("失败原因是缓存里直接用了 System.currentTimeMillis()，测试没法推进时间，过期分支根本走不到。"
                + "改成构造函数注入 java.time.Clock，测试用可以手动推进的假时钟。现在两组测试全部通过。");

        // ---------------------------------------------------------------- 第 4 轮
        user("顺便问一下，工具结果太长的时候是在哪截断的？上限是多少？");
        grep("找截断常量。", "MAX_TOOL_RESULT_CHARS", "src/main/java/com/paicli/tool");
        read("看出口那段逻辑。", "src/main/java/com/paicli/tool/ToolRegistry.java");
        read("看结果对象。", "src/main/java/com/paicli/tool/ToolOutput.java");
        explore(5);
        reply("在 ToolRegistry.executeToolOutput() 的出口统一截断，上限 MAX_TOOL_RESULT_CHARS = 80000 字符，"
                + "超出的部分会附一句提示告诉模型结果被截断了。所有工具，包括动态注册的 mcp__* 工具，都走这个出口。");

        // ---------------------------------------------------------------- 第 5 轮
        user("缓存命中的时候，在工具结果第一行加一个 (cached) 标记，让模型知道这是缓存里的结果，不是刚抓的。");
        read("看 web_fetch 结果是怎么拼出来的。", "src/main/java/com/paicli/web/WebFetcher.java");
        run("ToolRegistry 一千多行，write_file 整个重写不现实，用补丁把缓存接进 web_fetch 分支：先查缓存，命中就加标记返回。",
                "git apply <<'EOF'\n" + PATCH_WIRE_CACHE + "EOF\ngit diff --stat",
                " src/main/java/com/paicli/tool/ToolRegistry.java | 8 ++++++++\n 1 file changed, 8 insertions(+)\n");
        write("加测试 cachedResultIsMarked：同一个 URL 抓两次，第二次结果第一行应当是 (cached)。",
                "src/test/java/com/paicli/web/WebFetcherTest.java", CACHED_RESULT_TEST);
        run("先跑缓存本身的测试。", "mvn test -Dtest=WebFetchCacheTest -DskipTests=false",
                surefireSuccess("Tests run: 5, Failures: 0, Errors: 0, Skipped: 0"));
        explore(5);
        reply("缓存已经接进 ToolRegistry 的 web_fetch 分支：先查缓存，命中直接返回并标 (cached)，没命中才去抓、抓完写回缓存。"
                + "加了 cachedResultIsMarked，这次只跑了 WebFetchCacheTest，全部通过。");

        // ---------------------------------------------------------------- 第 6 轮
        user("还有：POST 请求和带 Authorization 头的请求一律不缓存，这些可能带着用户凭证。");
        read("看请求参数里能不能拿到方法和请求头。", "src/main/java/com/paicli/web/FetchResult.java");
        run("加判断：非 GET 或带 Authorization 头时既不读也不写缓存。",
                "git apply <<'EOF'\n" + PATCH_SKIP_UNSAFE + "EOF\ngit diff --stat",
                " src/main/java/com/paicli/tool/ToolRegistry.java | 10 +++++++---\n 1 file changed, 7 insertions(+), 3 deletions(-)\n");
        write("加两个测试。", "src/test/java/com/paicli/web/WebFetcherTest.java", UNSAFE_REQUEST_TESTS);
        run("跑新加的两个测试和缓存测试。",
                "mvn test -Dtest='WebFetcherTest#postRequestIsNotCached+authorizedRequestIsNotCached,WebFetchCacheTest' -DskipTests=false",
                surefireSuccess("Tests run: 7, Failures: 0, Errors: 0, Skipped: 0"));
        explore(10);
        reply("加好了：POST 和带 Authorization 头的请求直接走网络、不读也不写缓存，对应的两个测试通过。");

        // ---------------------------------------------------------------- 第 7 轮
        user("我想了一下，10 分钟太长了，网页内容可能早就变了，过期时间改成 5 分钟。");
        write("TTL 改成 5 分钟。", "src/main/java/com/paicli/web/WebFetchCache.java",
                cacheSourceV2().replace("ofMinutes(10)", "ofMinutes(5)"));
        write("测试里推进的时间跟着改成 6 分钟。", "src/test/java/com/paicli/web/WebFetchCacheTest.java", cacheTestV2(6));
        run("跑测试。", "mvn test -Dtest=WebFetchCacheTest -DskipTests=false",
                surefireSuccess("Tests run: 6, Failures: 0, Errors: 0, Skipped: 0"));
        explore(6);
        reply("TTL 已经改成 5 分钟（Duration.ofMinutes(5)），测试里推进时间的步长也同步改了。");

        // ---------------------------------------------------------------- 第 8 轮
        // 理由要和下面 grep 出来的真实调用方对得上：曾经写成「微信通道和 Runtime API 都调它」，
        // 而 grep 只找到 Main.java，摘要如实转述了 grep 结果，反被裁判判成和事实矛盾。
        user("注意：绝对不要改 ToolRegistry.executeTool 的方法签名，Main 里直接调它，还有七八个测试类也在直接调，改了会一片编译不过。");
        grep("看看都有谁在调 executeTool。", "executeTool(", "src/main/java/com/paicli");
        explore(6);
        reply("明白。缓存只接在 web_fetch 分支内部，executeTool 的签名一点都不动。");

        // ---------------------------------------------------------------- 第 9 轮
        user("缓存最多存 256 条，满了按 LRU 淘汰最久没用的。");
        write("改用 LinkedHashMap(accessOrder=true)，重写 removeEldestEntry。",
                "src/main/java/com/paicli/web/WebFetchCache.java", cacheSourceV3());
        write("加淘汰测试。", "src/test/java/com/paicli/web/WebFetchCacheTest.java",
                cacheTestV2(6).replace("    @Test\n    void missReturnsNull() {", EVICTION_TEST + "\n    @Test\n    void missReturnsNull() {"));
        run("跑测试。", "mvn test -Dtest=WebFetchCacheTest -DskipTests=false",
                surefireSuccess("Tests run: 7, Failures: 0, Errors: 0, Skipped: 0"));
        explore(6);
        reply("改用 LinkedHashMap(accessOrder=true) 并重写 removeEldestEntry，超过 256 条淘汰最久没访问的，没有引入新依赖。");

        // ---------------------------------------------------------------- 第 10 轮
        user("跑一下 quick 回归。");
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
        explore(6);
        reply("quick 回归里 WebFetcherTest.cachedResultIsMarked 失败了：(cached) 被加在了「🌐 抓取」那一行后面，"
                + "不在第一行。已改成放在第一行，重跑 -Pquick 全部 912 个用例通过。");

        // ---------------------------------------------------------------- 第 11 轮
        user("README 先别改，等我 review 完再说。AGENTS.md 先把缓存这一节加上。");
        read("看 AGENTS.md 里 web 相关的章节放在哪。", "AGENTS.md");
        write("在 AGENTS.md 加「web_fetch 缓存」一节。", "AGENTS.md", AGENTS_SECTION);
        explore(5);
        reply("AGENTS.md 已经加了「web_fetch 缓存」一节：TTL 5 分钟、256 条 LRU、POST 和带 Authorization 的请求不缓存、"
                + "命中时第一行标 (cached)。README 没动。还有一个问题没处理：WebFetchCache 里的 LinkedHashMap 没加锁，"
                + "ToolRegistry 会并行执行多个 web_fetch，同时读写可能出问题，需要加锁或者换成线程安全的实现。");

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
                        String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
                        return new StringBuilder().append(uri.getScheme()).append("://").append(host)
                                .append(uri.getPort() < 0 ? "" : ":" + uri.getPort())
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

    private static String cacheSourceV3() {
        return cacheSourceV2()
                .replace("ofMinutes(10)", "ofMinutes(5)")
                .replace("import java.util.HashMap;", "import java.util.LinkedHashMap;")
                .replace("    private final Map<String, Entry> entries = new HashMap<>();",
                        "    private static final int MAX_ENTRIES = 256;\n"
                                + "    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true) {\n"
                                + "        @Override\n"
                                + "        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {\n"
                                + "            return size() > MAX_ENTRIES;\n"
                                + "        }\n"
                                + "    };");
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

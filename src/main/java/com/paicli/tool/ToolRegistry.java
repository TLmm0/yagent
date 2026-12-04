package com.paicli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paicli.browser.BrowserAuditMetadata;
import com.paicli.browser.BrowserCheckResult;
import com.paicli.browser.BrowserConnector;
import com.paicli.browser.BrowserGuard;
import com.paicli.context.ContextProfile;
import com.paicli.hook.HookConfigLoader;
import com.paicli.hook.HookEvent;
import com.paicli.hook.HookPrompts;
import com.paicli.hook.HookResult;
import com.paicli.hook.HookRunner;
import com.paicli.lsp.LspDiagnosticReport;
import com.paicli.lsp.LspManager;
import com.paicli.mcp.protocol.McpToolDescriptor;
import com.paicli.policy.AuditLog;
import com.paicli.policy.CommandGuard;
import com.paicli.policy.CommandSandbox;
import com.paicli.policy.PathGuard;
import com.paicli.policy.PolicyException;
import com.paicli.runtime.CancellationContext;
import com.paicli.snapshot.RestoreResult;
import com.paicli.snapshot.SnapshotService;
import com.paicli.skill.Skill;
import com.paicli.skill.SkillFiles;
import com.paicli.skill.SkillContextBuffer;
import com.paicli.skill.SkillRegistry;
import com.paicli.web.FetchResult;
import com.paicli.web.HtmlExtractor;
import com.paicli.web.NetworkPolicy;
import com.paicli.web.SearchProvider;
import com.paicli.web.SearchProviderFactory;
import com.paicli.web.SearchResult;
import com.paicli.web.WebFetcher;
import com.paicli.web.WebSearchPrimeResults;

import java.io.File;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具注册表 - 管理所有可用工具
 */
public class ToolRegistry {
    /**
     * 只用于记录「结果被截断」这类静默降级——不留痕的能力裁剪查不出来：
     * 本项目踩过一次，工具权限闸在三分之一的轮次里给了模型零个工具，
     * 全靠日志里恰好打了 tools=0 才定位到。
     */
    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private static final ObjectMapper mapper = new ObjectMapper();
    private static final int DEFAULT_COMMAND_TIMEOUT_SECONDS = 60;
    private static final int DEFAULT_TOOL_BATCH_TIMEOUT_SECONDS = 90;
    private static final int MAX_PARALLEL_TOOLS = 4;
    private static final int MAX_COMMAND_OUTPUT_CHARS = 8_000;
    /**
     * 命令输出超长时保留开头和结尾，丢中间。报错、测试汇总、堆栈多在最后——只留开头的话，
     * 像 mvn test 失败这种输出，模型恰好看不到失败的是哪条。结尾分得多也是这个原因。
     */
    static final int COMMAND_OUTPUT_HEAD_CHARS = 2_000;
    static final int COMMAND_OUTPUT_TAIL_CHARS = MAX_COMMAND_OUTPUT_CHARS - COMMAND_OUTPUT_HEAD_CHARS;
    private static final int MAX_READ_FILE_LINES = 2_000;
    /**
     * read_file 单次结果的字符预算。行数上限管不住单行极长的文件
     * （压缩后的 JS、base64、单行 JSON），那种文件几十行就能撑爆上下文。
     */
    private static final int MAX_READ_FILE_CHARS = 40_000;
    /**
     * 所有工具结果的全局字符兜底。
     *
     * <p>取值高于每个工具自己的显式上限（grep 的 max_chars 最高 60000），所以正常路径下
     * 永远轮不到它——它只在某个工具<b>压根没有上限</b>时才起作用。</p>
     *
     * <p>为什么需要兜底而不是逐个补：{@code mcp__*} 工具是<b>动态注册</b>的，内容来自外部进程，
     * 没法逐个加上限，而且第三方 server 的行为会随版本变。逐个补还有个必然问题——
     * 以后新增工具时会忘。</p>
     */
    private static final int MAX_TOOL_RESULT_CHARS = 80_000;

    /** list_dir 单次条数上限。输出体积完全由磁盘决定，node_modules 这类目录能有上万条。 */
    private static final int MAX_LIST_DIR_ENTRIES = 300;

    private static final int MAX_GREP_RESULTS = 200;
    private static final int MAX_GREP_CONTEXT_LINES = 5;
    private static final int DEFAULT_GREP_MAX_CHARS = 24_000;
    private static final int MAX_GREP_MAX_CHARS = 60_000;
    private static final int DEFAULT_GREP_HEAD_LIMIT = 20;
    private static final String STEP_SEARCH_SERVER = "step_search";
    private static final String STEP_SEARCH_TOOL = "mcp__" + STEP_SEARCH_SERVER + "__web_search";
    private static final String STEP_FETCH_TOOL = "mcp__" + STEP_SEARCH_SERVER + "__web_fetch";
    private static final Set<String> SEARCH_EXCLUDED_DIRS = Set.of(
            ".git", ".paicli", "target", "node_modules", "dist", "build", "coverage", ".idea", ".gradle"
    );
    // write_file 单次写入字节数上限。LLM 想塞超大内容时通常是误生成（重复粘贴 / hallucinate 大段日志），
    // 5MB 对常规代码生成 / 文档撰写完全够用，超过即拒，避免磁盘灌满与误覆盖。
    private static final int MAX_WRITE_FILE_BYTES = 5 * 1024 * 1024;
    // 需要审计的内置工具（与 ApprovalPolicy 的 DANGEROUS_TOOLS 保持一致）；MCP 工具按前缀动态纳入审计。
    private static final Set<String> AUDIT_TOOLS = Set.of(
            "write_file", "edit_file", "execute_command", "create_project", "revert_turn");
    /** 改项目文件的工具。同一批里只要有一个，整批按原顺序逐个执行，见 {@link #executeTools}。 */
    private static final Set<String> FILE_WRITE_TOOLS = Set.of("write_file", "edit_file", "create_project", "revert_turn");
    /** edit_file 成功后回显改动处及前后几行，模型不用再读一遍就能核对缩进和上下文衔接。 */
    private static final int EDIT_SNIPPET_CONTEXT_LINES = 3;
    private static final int EDIT_SNIPPET_MAX_LINES = 30;
    /** read_file 输出的行号前缀（{@code "%5d | "}）。模型把它抄进 old_string 是匹配失败的常见原因。 */
    private static final Pattern READ_FILE_LINE_PREFIX = Pattern.compile("^\\s*\\d+ \\| ");
    private final Map<String, Tool> tools = new ConcurrentHashMap<>();
    private final Map<String, McpRegisteredTool> mcpTools = new ConcurrentHashMap<>();
    private final long commandTimeoutSeconds;
    private final long toolBatchTimeoutSeconds;
    private static final int DEFAULT_FETCH_MAX_CHARS = 8_000;
    private String projectPath = System.getProperty("user.dir");
    private PathGuard pathGuard = new PathGuard(projectPath);
    private CommandSandbox commandSandbox = CommandSandbox.fromEnvironment();
    /**
     * 这次 execute_command 已经由用户批准在沙箱外执行。只有 HitlToolRegistry 在人点了同意之后能设，
     * 见 {@link #runWithSandboxEscalationApproved}；没有审批面的入口（微信、Runtime API）永远拿不到。
     */
    private static final ThreadLocal<Boolean> SANDBOX_ESCALATION_APPROVED = ThreadLocal.withInitial(() -> false);
    private final AuditLog auditLog = new AuditLog();
    private SearchProvider searchProvider;
    /**
     * web_search 里调智谱搜索 MCP 的等待上限。不用 MCP 通用的 60 秒：正常返回 2 秒左右，
     * 2026-10-14 实测它会间歇性不响应，每次都要等满 60 秒才退回 provider，用户看到的是整整一分钟没有动静。
     */
    static final String SEARCH_PRIME_TIMEOUT_PROPERTY = "paicli.search.prime.timeout.seconds";
    private static final long DEFAULT_SEARCH_PRIME_TIMEOUT_SECONDS = 15;
    /**
     * 智谱搜索 MCP 失败一次后，这么久之内的 web_search 直接走 provider，不再先等它一轮。
     * 不做成整个会话都不再试：只订了 Coding Plan 的账户走 provider 是 1113 余额不足，
     * MCP 一次偶发超时就让后面所有搜索都失败，代价比隔几分钟再试一次大得多。
     */
    static final String SEARCH_PRIME_COOLDOWN_PROPERTY = "paicli.search.prime.cooldown.seconds";
    private static final long DEFAULT_SEARCH_PRIME_COOLDOWN_SECONDS = 300;
    /** System.nanoTime() 时间点，在它之前跳过搜索 MCP；0 表示没在冷却。 */
    private volatile long searchPrimeSkipUntilNanos;
    private WebFetcher webFetcher;
    private HtmlExtractor htmlExtractor;
    private NetworkPolicy networkPolicy;
    private ContextProfile contextProfile = ContextProfile.from(null);
    private BrowserGuard browserGuard;
    private BrowserConnector browserConnector;
    private MemoryWriter memorySaver;
    private SkillRegistry skillRegistry;
    private SkillContextBuffer skillContextBuffer;
    private java.util.function.BiConsumer<String, String[]> writeFileObserver = (p, ba) -> {};
    private LspManager lspManager = new LspManager(projectPath);
    private SnapshotService snapshotService = SnapshotService.forProject(Path.of(projectPath));
    private boolean customSnapshotService;
    private volatile String currentProvider = "";
    private volatile String currentModel = "";
    private volatile SubAgentSpawner subAgentSpawner;
    private volatile MemoryRecaller memoryRecaller;
    /**
     * 用户配置的 hook。放在 registry 上而不是 Agent 上：主 Agent、子 Agent、微信、Runtime API 共用同一个执行底座，
     * PreToolUse / PostToolUse 在 {@link #runInvocation} 里包一层，哪条路径调工具都绕不开。默认什么都不做。
     */
    private volatile HookRunner hooks = HookRunner.disabled();

    /** spawn_agent 只在派生器注入后才注册，工具名同时是子 Agent 白名单里必须排除的项。 */
    public static final String SPAWN_AGENT_TOOL = "spawn_agent";

    /** recall_memory 只在读取器注入后才注册，与 spawn_agent 同一套路。 */
    public static final String RECALL_MEMORY_TOOL = "recall_memory";

    /**
     * 按 id 或关键词取长期记忆全文。
     *
     * <p>system prompt 里注入的是记忆索引（id + 摘要），模型判断某条相关时用这个取全文。
     * 相关性判断交给模型，不在检索层用关键词打分预筛。</p>
     */
    public interface MemoryRecaller {
        /** @param ids 记忆 id 列表；返回已渲染好的文本，找不到时返回空串 */
        String recallByIds(List<String> ids);

        /** @param query 关键词；给索引里被预算截断的条目兜底 */
        String recallByQuery(String query);

        /**
         * 由两个函数拼一个实现。
         *
         * <p>{@code tool} 与 {@code memory} 两个包互不依赖，适配放在同时依赖两者的
         * {@code agent} 包里做，与 {@code setScopedMemorySaver} 的接法一致。</p>
         */
        static MemoryRecaller of(Function<List<String>, String> byIds, Function<String, String> byQuery) {
            return new MemoryRecaller() {
                @Override
                public String recallByIds(List<String> ids) {
                    return byIds.apply(ids);
                }

                @Override
                public String recallByQuery(String query) {
                    return byQuery.apply(query);
                }
            };
        }
    }

    public ToolRegistry() {
        this(DEFAULT_COMMAND_TIMEOUT_SECONDS, DEFAULT_TOOL_BATCH_TIMEOUT_SECONDS);
    }

    ToolRegistry(long commandTimeoutSeconds) {
        this(commandTimeoutSeconds, Math.max(commandTimeoutSeconds + 5, DEFAULT_TOOL_BATCH_TIMEOUT_SECONDS));
    }

    ToolRegistry(long commandTimeoutSeconds, long toolBatchTimeoutSeconds) {
        this.commandTimeoutSeconds = commandTimeoutSeconds;
        this.toolBatchTimeoutSeconds = toolBatchTimeoutSeconds;
        // 注册内置工具
        registerFileTools();
        registerShellTools();
        registerCodeTools();
        registerWebTools();
        registerBrowserTools();
        registerMemoryTools();
        registerSkillTools();
        registerSnapshotTools();
    }

    /**
     * 设置代码检索的项目路径
     */
    /** 对话历史被清空（/clear）。子类借此丢掉只对当前上下文有效的状态，比如外部内容标记。 */
    public void onConversationCleared() {
    }

    public void setProjectPath(String projectPath) {
        this.projectPath = projectPath;
        this.pathGuard = new PathGuard(projectPath);
        this.lspManager.setProjectPath(projectPath);
        if (!customSnapshotService) {
            this.snapshotService.close();
            this.snapshotService = SnapshotService.forProject(Path.of(projectPath));
        }
    }

    /**
     * 获取代码检索的项目路径
     */
    public String getProjectPath() {
        return projectPath;
    }

    /** 入口在构造 Agent 之前调用；之后 Agent / 子 Agent 经 {@link #hooks()} 拿到同一个实例。 */
    public void setHooks(HookRunner hooks) {
        this.hooks = hooks == null ? HookRunner.disabled() : hooks;
    }

    public HookRunner hooks() {
        return hooks;
    }

    public void setContextProfile(ContextProfile contextProfile) {
        if (contextProfile != null) {
            this.contextProfile = contextProfile;
        }
    }

    public ContextProfile getContextProfile() {
        return contextProfile;
    }

    public void setCurrentModel(String provider, String model) {
        this.currentProvider = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        this.currentModel = model == null ? "" : model.trim().toLowerCase(Locale.ROOT);
    }

    public void setBrowserGuard(BrowserGuard browserGuard) {
        this.browserGuard = browserGuard;
    }

    protected BrowserGuard getBrowserGuard() {
        return browserGuard;
    }

    public boolean isSharedBrowserSession() {
        return browserGuard != null && browserGuard.isSharedMode();
    }

    public boolean hasAgentOwnedCurrentBrowserPage() {
        return browserGuard != null && browserGuard.hasAgentOwnedCurrentPage();
    }

    public void setBrowserConnector(BrowserConnector browserConnector) {
        this.browserConnector = browserConnector;
    }

    /**
     * 写入长期记忆。
     *
     * <p>{@code summary} 是可选的一行摘要，进「长期记忆索引」时优先用它——
     * 比按字符截断内容准。短事实可以不给，索引会直接用全文。</p>
     *
     * <p>{@code scope}、{@code type}、{@code replaces} 原样透传，没给就是 null：冲突更新时没给的
     * scope / type 要沿用旧条目的，在这里补默认值就分不清「没给」和「给了 project」。</p>
     */
    public interface MemoryWriter {
        /**
         * @param replaces 这条新事实取代的已有记忆 id（逗号分隔），{@code none} 表示确认新增，null 表示没表态
         * @return 给模型看的结果；返回 null 时按「已保存」回显
         */
        String save(String fact, String scope, String summary, String type, String replaces);
    }

    public void setMemorySaver(Consumer<String> memorySaver) {
        this.memorySaver = memorySaver == null
                ? null
                : (fact, scope, summary, type, replaces) -> {
                    memorySaver.accept(fact);
                    return null;
                };
    }

    public void setScopedMemorySaver(BiConsumer<String, String> memorySaver) {
        this.memorySaver = memorySaver == null
                ? null
                : (fact, scope, summary, type, replaces) -> {
                    memorySaver.accept(fact, normalizeMemoryScope(scope));
                    return null;
                };
    }

    private static String normalizeMemoryScope(String scope) {
        return "global".equalsIgnoreCase(scope == null ? null : scope.trim()) ? "global" : "project";
    }

    public void setMemoryWriter(MemoryWriter memoryWriter) {
        this.memorySaver = memoryWriter;
    }

    /**
     * 注入长期记忆读取器，同时注册 {@code recall_memory} 工具。
     *
     * <p>与 {@code spawn_agent} 同一套路：没有注入时这个工具不会出现在
     * {@link #getToolDefinitions()} 里，模型看不到就不会调用，不需要在提示词里解释
     * “这个工具当前不可用”。传 null 可以撤销注册。</p>
     */
    public synchronized void setMemoryRecaller(MemoryRecaller memoryRecaller) {
        this.memoryRecaller = memoryRecaller;
        if (memoryRecaller == null) {
            tools.remove(RECALL_MEMORY_TOOL);
            return;
        }
        registerRecallMemoryTool();
    }

    /**
     * 注入只读子 Agent 派生器，同时注册 {@code spawn_agent} 工具。
     *
     * <p>没有注入时这个工具不会出现在 {@link #getToolDefinitions()} 里——模型看不到就不会调用，
     * 不需要在提示词里解释"这个工具当前不可用"。传 null 可以撤销注册。</p>
     */
    public synchronized void setSubAgentSpawner(SubAgentSpawner spawner) {
        this.subAgentSpawner = spawner;
        if (spawner == null) {
            tools.remove(SPAWN_AGENT_TOOL);
            return;
        }
        registerSpawnAgentTool();
    }

    private void registerSpawnAgentTool() {
        tools.put(SPAWN_AGENT_TOOL, new Tool(
                SPAWN_AGENT_TOOL,
                "派一个只读子 Agent 去查清一件需要翻很多文件才能回答的事，只把结论带回来。"
                        + "子 Agent 有自己独立的上下文，它读过的文件全文、搜索命中行都留在它那边，不会进入你的上下文——"
                        + "所以宽范围探索（\"这个功能在哪实现的\"、\"XX 是怎么串起来的\"）用它比你自己 grep 一轮轮读省得多。"
                        + "它只能用 read_file / list_dir / glob_files / grep_code，不能改文件、不能执行命令、不能联网、也不能再派生子 Agent。"
                        + "task 要写清你想知道什么以及判断标准，它只回一段文字摘要，不返回文件内容。"
                        + "已经知道确切文件路径时直接 read_file，不要绕这一圈。",
                createParameters(new Param("task", "string",
                        "要查清楚的事情，用自然语言写明目标和判断标准", true)),
                args -> {
                    String task = args.get("task");
                    if (task == null || task.isBlank()) {
                        return "spawn_agent 失败: task 不能为空";
                    }
                    SubAgentSpawner spawner = this.subAgentSpawner;
                    if (spawner == null) {
                        return "spawn_agent 失败: 子 Agent 派生器未初始化";
                    }
                    try {
                        String summary = spawner.explore(task);
                        return summary == null || summary.isBlank()
                                ? "子 Agent 没有得出结论。"
                                : summary;
                    } catch (Exception e) {
                        // 与本类其他工具一致：异常只作为文本回给模型，让它自己决定改问法还是换手段。
                        return "spawn_agent 失败: " + e.getMessage();
                    }
                }
        ));
    }

    public void setSkillRegistry(SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    public SkillRegistry getSkillRegistry() {
        return skillRegistry;
    }

    public void setSkillContextBuffer(SkillContextBuffer skillContextBuffer) {
        this.skillContextBuffer = skillContextBuffer;
    }

    public SkillContextBuffer getSkillContextBuffer() {
        return skillContextBuffer;
    }

    /**
     * 注册 write_file / edit_file 写入观察者：参数 (path, [before, after])，
     * before == null 表示新建文件或读不出原文。
     * 用于把文件写入接到行内 diff 渲染等只读副作用里；
     * 观察者抛异常不影响工具主路径。
     */
    public void setWriteFileObserver(java.util.function.BiConsumer<String, String[]> observer) {
        this.writeFileObserver = observer == null ? (p, ba) -> {} : observer;
    }

    public void setLspManager(LspManager lspManager) {
        this.lspManager = lspManager == null ? new LspManager(projectPath) : lspManager;
        this.lspManager.setProjectPath(projectPath);
    }

    public LspDiagnosticReport flushPendingLspDiagnostics() {
        return lspManager == null ? LspDiagnosticReport.EMPTY : lspManager.flushPendingDiagnostics();
    }

    public SnapshotService getSnapshotService() {
        return snapshotService;
    }

    public void setSnapshotService(SnapshotService snapshotService) {
        this.snapshotService = snapshotService == null ? SnapshotService.forProject(Path.of(projectPath)) : snapshotService;
        this.customSnapshotService = snapshotService != null;
    }

    /**
     * 注册文件操作工具
     */
    private void registerFileTools() {
        // read_file 工具
        tools.put("read_file", new Tool(
                "read_file",
                "读取文件内容（仅限项目根目录之内）；单次最多 2000 行 / 40000 字符，超出会截断并提示用 offset 继续读",
                createParameters(
                        new Param("path", "string", "文件路径", true),
                        new Param("offset", "integer", "起始行号，1 表示第一行；省略时从第 1 行开始", false),
                        new Param("limit", "integer", "最多读取多少行；省略即按上限 2000 行", false)
                ),
                args -> {
                    Path safe = pathGuard.resolveSafe(args.get("path"));
                    try {
                        return readFileForTool(safe, args);
                    } catch (Exception e) {
                        return "读取文件失败: " + e.getMessage();
                    }
                }
        ));

        // write_file 工具
        tools.put("write_file", new Tool(
                "write_file",
                "写入文件内容（仅限项目根目录之内，单文件 5MB 上限）",
                createParameters(
                        new Param("path", "string", "文件路径", true),
                        new Param("content", "string", "文件内容", true)
                ),
                args -> {
                    String path = args.get("path");
                    String content = args.get("content") == null ? "" : args.get("content");
                    checkWriteSize(content);
                    Path safe = pathGuard.resolveSafe(path);
                    rejectHookConfigWrite(safe);
                    String before = null;
                    try {
                        if (Files.exists(safe) && Files.isRegularFile(safe)) {
                            before = Files.readString(safe);
                        }
                    } catch (Exception ignored) {
                        // 二进制 / 大文件 / 编码错读不出来时，前文当 null 处理（diff 退化为长度提示）
                    }
                    try {
                        Path parent = safe.getParent();
                        if (parent != null) {
                            Files.createDirectories(parent);
                        }
                        Files.writeString(safe, content);
                        try {
                            writeFileObserver.accept(path, new String[]{before, content});
                        } catch (Exception ignored) {
                            // observer 失败不能影响 write_file 主路径
                        }
                        runPostEditLspHook(path, safe);
                        return "文件已写入: " + path;
                    } catch (Exception e) {
                        return "写入文件失败: " + e.getMessage();
                    }
                }
        ));

        // edit_file 工具：只替换要改的那一段，不用为改几行重写整个文件
        tools.put("edit_file", new Tool(
                "edit_file",
                "精确替换文件里的一段文本（仅限项目根目录之内）。修改已有文件优先用它：只给出要改的那一段，不必重写全文；"
                        + "新建文件或整体重写才用 write_file。old_string 必须和文件原文逐字一致（包括缩进和换行，"
                        + "不要带 read_file 输出的行号前缀），并且在文件里只出现一次；不唯一时多带几行上下文，"
                        + "确实要全部替换时设 replace_all=true",
                createParameters(
                        new Param("path", "string", "文件路径", true),
                        new Param("old_string", "string", "要被替换的原文，必须与文件内容逐字一致", true),
                        new Param("new_string", "string", "替换后的文本；传空字符串表示删掉这段", true),
                        new Param("replace_all", "boolean", "为 true 时替换所有出现处；默认要求恰好出现一处", false)
                ),
                this::editFile
        ));

        // list_dir 工具
        tools.put("list_dir", new Tool(
                "list_dir",
                "列出目录内容（仅限项目根目录之内）；单次最多返回 " + MAX_LIST_DIR_ENTRIES + " 条，超出会截断",
                createParameters(
                        new Param("path", "string", "目录路径", true),
                        new Param("max_results", "integer",
                                "最多返回多少条，默认 " + MAX_LIST_DIR_ENTRIES + "，上限同值", false)
                ),
                args -> {
                    Path safe = pathGuard.resolveSafe(args.get("path"));
                    try {
                        File[] files = safe.toFile().listFiles();
                        if (files == null) {
                            return "目录为空或不存在";
                        }
                        // 条数上限：输出体积完全由磁盘上有什么决定，node_modules / target
                        // 这类目录能有上万条。目录名先排序，保证截断后的结果稳定可复现。
                        java.util.Arrays.sort(files, java.util.Comparator
                                .comparing(File::isDirectory).reversed()
                                .thenComparing(File::getName));
                        int limit = clamp(parseInt(args.get("max_results"), MAX_LIST_DIR_ENTRIES),
                                1, MAX_LIST_DIR_ENTRIES);
                        int shown = Math.min(limit, files.length);
                        StringBuilder sb = new StringBuilder("目录内容:\n");
                        for (int i = 0; i < shown; i++) {
                            File f = files[i];
                            sb.append(f.isDirectory() ? "[D] " : "[F] ")
                              .append(f.getName())
                              .append("\n");
                        }
                        if (shown < files.length) {
                            sb.append("...(共 ").append(files.length).append(" 条，已截断到前 ")
                              .append(shown).append(" 条。请用 glob_files 按模式过滤，或进入子目录)");
                        }
                        return sb.toString();
                    } catch (Exception e) {
                        return "列出目录失败: " + e.getMessage();
                    }
                }
        ));

        tools.put("glob_files", new Tool(
                "glob_files",
                "按文件名 glob 查找项目内文件（只读、实时、尊重常见忽略目录）；适合先定位候选文件，例如 **/*Service.java",
                createParameters(
                        new Param("pattern", "string", "glob 模式，例如 **/*.java、**/*Controller*、README.md", true),
                        new Param("path", "string", "搜索起始目录，默认 .", false),
                        new Param("max_results", "integer", "最多返回结果数，默认 50，上限 200", false)
                ),
                args -> globFiles(args)
        ));

        tools.put("grep_code", new Tool(
                "grep_code",
                "在项目内按关键字或正则实时搜索代码（只读、优先 ripgrep、返回文件和行号）；适合精确符号/字符串定位，找到后再 read_file 读取上下文",
                createParameters(
                        new Param("pattern", "string", "要搜索的关键字或正则", true),
                        new Param("path", "string", "搜索起始目录，默认 .", false),
                        new Param("glob", "string", "可选文件 glob 过滤，例如 **/*.java", false),
                        new Param("regex", "boolean", "是否按 Java 正则解释 pattern，默认 false 表示字面量搜索", false),
                        new Param("case_sensitive", "boolean", "是否大小写敏感，默认 true", false),
                        new Param("context_lines", "integer", "每条命中前后上下文行数，默认 0，上限 5", false),
                        new Param("max_results", "integer", "最多返回命中数，默认 50，上限 200", false),
                        new Param("head_limit", "integer", "单个文件最多返回多少条命中，默认 20，上限 50", false),
                        new Param("max_chars", "integer", "单次工具结果字符预算，默认 24000，上限 60000", false)
                ),
                args -> grepCode(args)
        ));
    }

    /**
     * 读取文件的指定行段，不带 offset/limit 时从第 1 行读到上限。
     *
     * <p><b>不存在「读全文」这条路径。</b>此前省略 offset/limit 会走
     * {@code Files.readString(file)} 直接返回整个文件——{@link #MAX_READ_FILE_LINES}
     * 只在带参分支生效，工具 description 里承诺的「最大 2000 行」在无参时是空话。
     * 而模型绝大多数读取都不带参数，于是「不要整段读大文件」实际上只是提示词里的一句
     * 自觉约定，没有任何代码拦得住：一个几万行的文件会整个进上下文，且全局没有兜底截断
     * （{@code grep_code} 的 max_chars 只管它自己，web fetch 同理）。</p>
     *
     * <p>两道上限缺一不可：行数管住普通源码，字符预算管住单行极长的文件
     * （压缩后的 JS、base64、单行 JSON）——那种文件 100 行就能撑爆上下文。</p>
     */
    private String readFileForTool(Path file, Map<String, String> args) throws IOException {
        if (!Files.isRegularFile(file)) {
            return "读取文件失败: 不是普通文件";
        }

        int offset = Math.max(1, parseInt(args.get("offset"), 1));
        int limit = Math.max(1, Math.min(parseInt(args.get("limit"), MAX_READ_FILE_LINES), MAX_READ_FILE_LINES));
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int total = lines.size();
        if (offset > total) {
            return "文件内容: " + file.getFileName() + " 共 " + total + " 行，offset 超出范围";
        }

        int from = offset - 1;
        int to = Math.min(from + limit, total);

        // 先渲染正文再写头部：字符预算可能让实际结束行早于 to，
        // 头部若按 to 写就会声称「lines 1-1709 of 1709」而正文只到 793 行，
        // 模型会以为已经读全，不再续读。
        StringBuilder body = new StringBuilder();
        int budget = MAX_READ_FILE_CHARS;
        int lastRendered = from;
        boolean truncatedByChars = false;
        for (int i = from; i < to; i++) {
            String line = String.format("%5d | %s%n", i + 1, lines.get(i));
            if (budget - line.length() < 0 && lastRendered > from) {
                // 至少渲染一行再谈预算，否则超长单行文件会返回一个没有任何内容的空壳
                truncatedByChars = true;
                break;
            }
            body.append(line);
            budget -= line.length();
            lastRendered = i + 1;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("文件内容: ").append(file.getFileName())
                .append(" (lines ").append(offset).append("-").append(lastRendered)
                .append(" of ").append(total).append(")\n")
                .append(body);

        if (truncatedByChars) {
            sb.append("...(已达字符预算 ").append(MAX_READ_FILE_CHARS)
                    .append("，可用 offset=").append(lastRendered + 1).append(" 继续读取)");
        } else if (lastRendered < total) {
            sb.append("...(已截断，可用 offset=").append(lastRendered + 1).append(" 继续读取)");
        }
        return sb.toString().trim();
    }

    /**
     * edit_file：按原文精确替换。只有 write_file 时，改一行也要让模型把整个文件重新输出一遍——
     * 大文件又慢又贵，read_file 一次读不全的文件，没重读到的部分还会被悄悄写坏。
     *
     * <p>要求 old_string 恰好出现一次：出现多次时改哪一处只能靠猜，猜错了改的是别处的同名代码，
     * 工具却照样报成功。所以宁可报错，并告诉模型出现在哪几行，让它多带上下文。</p>
     *
     * <p>失败信息统一以「修改文件失败」开头，{@link #looksLikeFailureText} 据此把这次调用记为失败。</p>
     */
    private String editFile(Map<String, String> args) {
        String path = args.get("path");
        String oldString = args.get("old_string");
        String newString = args.get("new_string") == null ? "" : args.get("new_string");
        boolean replaceAll = Boolean.parseBoolean(args.get("replace_all"));
        if (oldString == null || oldString.isEmpty()) {
            return "修改文件失败: old_string 不能为空；新建文件请用 write_file";
        }
        if (oldString.equals(newString)) {
            return "修改文件失败: old_string 和 new_string 相同，没有任何改动";
        }
        Path safe = pathGuard.resolveSafe(path);
        rejectHookConfigWrite(safe);
        if (!Files.isRegularFile(safe)) {
            return "修改文件失败: " + path + " 不存在或不是普通文件；新建文件请用 write_file";
        }
        String before;
        try {
            before = Files.readString(safe);
        } catch (CharacterCodingException e) {
            return "修改文件失败: " + path + " 不是 UTF-8 文本，不能用 edit_file 修改";
        } catch (IOException e) {
            return "修改文件失败: " + e.getMessage();
        }

        // read_file 按行读出来，模型看到的原文里没有 \r。整份都是 CRLF 的文件，
        // 把两段文本的换行都换成 \r\n 再匹配和替换，文件原来的换行风格也就保住了。
        String target = oldString;
        String replacement = newString;
        if (usesCrlfOnly(before) && !oldString.contains("\r")) {
            target = toCrlf(oldString);
            replacement = toCrlf(newString);
        }

        List<Integer> positions = occurrences(before, target);
        if (positions.isEmpty()) {
            return "修改文件失败: 在 " + path + " 里没有找到 old_string。" + editNotFoundHint(oldString);
        }
        if (positions.size() > 1 && !replaceAll) {
            return "修改文件失败: old_string 在 " + path + " 里出现了 " + positions.size() + " 次（"
                    + describeLines(before, positions) + "），无法确定改哪一处。"
                    + "请在 old_string 里多带几行上下文让它只出现一次；确实要全部替换时设 replace_all=true";
        }

        String after;
        if (replaceAll) {
            after = before.replace(target, replacement);
        } else {
            int index = positions.get(0);
            after = before.substring(0, index) + replacement + before.substring(index + target.length());
        }
        checkWriteSize(after);
        try {
            Files.writeString(safe, after);
        } catch (IOException e) {
            return "修改文件失败: " + e.getMessage();
        }
        try {
            writeFileObserver.accept(path, new String[]{before, after});
        } catch (Exception ignored) {
            // observer 失败不能影响 edit_file 主路径
        }
        runPostEditLspHook(path, safe);

        if (positions.size() > 1) {
            return "文件已修改: " + path + "，共替换 " + positions.size() + " 处（原文"
                    + describeLines(before, positions) + "）";
        }
        // 只替换一处时，替换文本在新内容里的起点和原文里的位置相同
        return "文件已修改: " + path + "\n" + editedSnippet(after, positions.get(0), replacement.length());
    }

    /** 不重叠地找出 target 的所有出现位置，和 {@link String#replace} 的替换口径一致。 */
    private static List<Integer> occurrences(String content, String target) {
        List<Integer> positions = new ArrayList<>();
        int index = content.indexOf(target);
        while (index >= 0) {
            positions.add(index);
            index = content.indexOf(target, index + target.length());
        }
        return positions;
    }

    /** 文件里有换行、并且每个换行都是 \r\n。混用两种换行的文件不做转换，只按原文匹配。 */
    private static boolean usesCrlfOnly(String content) {
        int index = content.indexOf('\n');
        if (index < 0) {
            return false;
        }
        while (index >= 0) {
            if (index == 0 || content.charAt(index - 1) != '\r') {
                return false;
            }
            index = content.indexOf('\n', index + 1);
        }
        return true;
    }

    private static String toCrlf(String text) {
        return text.replace("\r\n", "\n").replace("\n", "\r\n");
    }

    private static String editNotFoundHint(String oldString) {
        String firstLine = oldString.lines().filter(line -> !line.isBlank()).findFirst().orElse("");
        if (READ_FILE_LINE_PREFIX.matcher(firstLine).find()) {
            return "old_string 里带了 read_file 输出的行号前缀（形如「   12 | 」），去掉前缀、只保留原文再试";
        }
        return "请先用 read_file 查看当前原文，逐字复制要改的那一段（注意缩进、空格和换行），不要凭记忆改写";
    }

    /** 「第 12、40、77 行」，最多列 10 处；同一行出现多次只列一次。 */
    private static String describeLines(String content, List<Integer> positions) {
        StringJoiner joiner = new StringJoiner("、", "第 ", " 行");
        int line = 1;
        int cursor = 0;
        int lastListed = 0;
        int listed = 0;
        for (int position : positions) {
            line += countNewlines(content, cursor, position);
            cursor = position;
            if (line == lastListed) {
                continue;
            }
            if (listed == 10) {
                joiner.add("…");
                break;
            }
            joiner.add(String.valueOf(line));
            lastListed = line;
            listed++;
        }
        return joiner.toString();
    }

    private static int countNewlines(String content, int from, int to) {
        int count = 0;
        for (int i = from; i < to; i++) {
            if (content.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    /** 改动处及前后几行，格式和 read_file 一致（行号 | 原文）；改动很长时只留开头。 */
    private static String editedSnippet(String content, int start, int length) {
        String[] lines = content.split("\r?\n", -1);
        int total = content.endsWith("\n") ? Math.max(1, lines.length - 1) : lines.length;
        int firstChanged = 1 + countNewlines(content, 0, start);
        int lastChanged = length == 0 ? firstChanged : 1 + countNewlines(content, 0, start + length - 1);
        int from = Math.max(1, firstChanged - EDIT_SNIPPET_CONTEXT_LINES);
        int to = Math.min(total, lastChanged + EDIT_SNIPPET_CONTEXT_LINES);
        boolean clipped = to - from + 1 > EDIT_SNIPPET_MAX_LINES;
        if (clipped) {
            to = from + EDIT_SNIPPET_MAX_LINES - 1;
        }
        StringBuilder sb = new StringBuilder("改动后的片段（第 ").append(from).append("-").append(to).append(" 行）：\n");
        for (int i = from; i <= to; i++) {
            sb.append(String.format("%5d | %s%n", i, lines[i - 1]));
        }
        if (clipped) {
            sb.append("...(改动较长，其余部分可用 read_file offset=").append(to + 1).append(" 查看)");
        }
        return sb.toString().trim();
    }

    private String globFiles(Map<String, String> args) {
        String pattern = args.get("pattern");
        if (pattern == null || pattern.isBlank()) {
            return "文件匹配失败: pattern 不能为空";
        }
        Path root = pathGuard.resolveSafe(args.getOrDefault("path", "."));
        int maxResults = clamp(parseInt(args.get("max_results"), 50), 1, MAX_GREP_RESULTS);
        Path projectRoot = pathGuard.getRootPath();
        PathMatcher matcher = projectRoot.getFileSystem().getPathMatcher("glob:" + normalizeGlob(pattern));
        PathMatcher fileNameMatcher = projectRoot.getFileSystem().getPathMatcher("glob:" + normalizeFileNameGlob(pattern));
        List<String> matches = new ArrayList<>();

        try {
            Files.walkFileTree(root, new SearchFileVisitor(projectRoot, path -> {
                if (matches.size() >= maxResults) {
                    return;
                }
                Path relative = projectRoot.relativize(path);
                if (matcher.matches(relative) || fileNameMatcher.matches(path.getFileName())) {
                    matches.add(relative.toString());
                }
            }));
        } catch (Exception e) {
            return "文件匹配失败: " + e.getMessage();
        }

        if (matches.isEmpty()) {
            return "未找到匹配文件: " + pattern;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("匹配文件 ").append(matches.size()).append(" 个");
        if (matches.size() >= maxResults) {
            sb.append("（已达到上限 ").append(maxResults).append("）");
        }
        sb.append(":\n");
        for (int i = 0; i < matches.size(); i++) {
            sb.append(i + 1).append(". ").append(matches.get(i)).append("\n");
        }
        return sb.toString().trim();
    }

    private String grepCode(Map<String, String> args) {
        String query = args.get("pattern");
        if (query == null || query.isBlank()) {
            return "代码搜索失败: pattern 不能为空";
        }
        Path root = pathGuard.resolveSafe(args.getOrDefault("path", "."));
        Path projectRoot = pathGuard.getRootPath();
        int maxResults = clamp(parseInt(args.get("max_results"), 50), 1, MAX_GREP_RESULTS);
        int contextLines = clamp(parseInt(args.get("context_lines"), 0), 0, MAX_GREP_CONTEXT_LINES);
        boolean regex = parseBoolean(args.get("regex"), false);
        boolean caseSensitive = parseBoolean(args.get("case_sensitive"), true);
        int headLimit = clamp(parseInt(args.get("head_limit"), DEFAULT_GREP_HEAD_LIMIT), 1, 50);
        int maxChars = clamp(parseInt(args.get("max_chars"), DEFAULT_GREP_MAX_CHARS), 1_000, MAX_GREP_MAX_CHARS);
        CodeSearchRequest request = new CodeSearchRequest(
                query,
                root,
                projectRoot,
                args.get("glob"),
                regex,
                caseSensitive,
                contextLines,
                maxResults,
                headLimit
        );
        CodeSearchResult result = new RipgrepCodeSearchEngine(SEARCH_EXCLUDED_DIRS).search(request);

        if (!result.partialReason().isBlank() && result.matches().isEmpty()) {
            return "代码搜索失败: " + result.partialReason();
        }
        if (result.matches().isEmpty()) {
            return "未找到匹配内容: " + query;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("匹配结果 ").append(result.matches().size()).append(" 条")
                .append(" (engine=").append(result.engine()).append(")");
        if (result.partial()) {
            sb.append("（partial: ").append(result.partialReason()).append("）");
        }
        sb.append(":\n");
        boolean truncatedByChars = false;
        int rendered = 0;
        for (int i = 0; i < result.matches().size(); i++) {
            GrepMatch match = result.matches().get(i);
            String matchHeader = (i + 1) + ". " + match.file() + ":" + match.lineNumber() + "\n";
            if (sb.length() + matchHeader.length() > maxChars) {
                truncatedByChars = true;
                break;
            }
            sb.append(i + 1).append(". ").append(match.file()).append(":").append(match.lineNumber()).append("\n");
            for (ContextLine line : match.context()) {
                String marker = line.lineNumber() == match.lineNumber() ? ">" : " ";
                String contextLine = String.format("   %s%5d | %s%n", marker, line.lineNumber(), line.text());
                if (sb.length() + contextLine.length() > maxChars) {
                    truncatedByChars = true;
                    break;
                }
                sb.append(contextLine);
            }
            rendered++;
            if (truncatedByChars) {
                break;
            }
        }
        if (truncatedByChars) {
            sb.append("\npartial: true（已达到 max_chars=").append(maxChars).append("，请缩小 path/glob/pattern 或提高 offset 后 read_file）");
        } else if (result.partial()) {
            sb.append("\npartial: true（").append(result.partialReason()).append("，请缩小 path/glob/pattern 继续搜索）");
        }
        appendSuggestedReads(sb, result.matches().subList(0, Math.min(rendered, result.matches().size())));
        return sb.toString().trim();
    }

    private void appendSuggestedReads(StringBuilder sb, List<GrepMatch> matches) {
        if (matches.isEmpty()) {
            return;
        }
        sb.append("\nsuggested_reads:");
        Set<String> seen = new LinkedHashSet<>();
        for (GrepMatch match : matches) {
            if (seen.size() >= 3 || !seen.add(match.file())) {
                continue;
            }
            int offset = Math.max(1, match.lineNumber() - 20);
            sb.append("\n- read_file {\"path\":\"")
                    .append(match.file().replace("\\", "\\\\").replace("\"", "\\\""))
                    .append("\",\"offset\":").append(offset)
                    .append(",\"limit\":80}");
        }
    }

    /**
     * 注册Shell命令工具
     */
    private void registerShellTools() {
        tools.put("execute_command", new Tool(
                "execute_command",
                "在当前项目目录中执行短时 Shell 命令（默认 60 秒超时，不允许全盘扫描）。" + commandSandbox.toolDescription(),
                createParameters(
                        new Param("command", "string", "要执行的命令", true),
                        new Param("escalate", "boolean",
                                "为 true 时申请在沙箱外执行（可以联网、可以写项目外的文件），每次都要用户批准；"
                                        + "只在命令因沙箱限制失败后使用", false),
                        new Param("reason", "string", "申请在沙箱外执行的理由，会原样展示给用户", false)
                ),
                this::executeCommand
        ));
    }

    public CommandSandbox getCommandSandbox() {
        return commandSandbox;
    }

    /** 换一个沙箱配置（测试用），execute_command 的工具说明跟着重新生成。 */
    public void setCommandSandbox(CommandSandbox commandSandbox) {
        this.commandSandbox = Objects.requireNonNull(commandSandbox, "commandSandbox");
        registerShellTools();
    }

    /**
     * 在「用户已批准这次在沙箱外执行」的状态下跑一次工具调用。只给审批层用：
     * {@code HitlToolRegistry} 在人点了同意之后，把对父类 executeToolOutput 的调用包在这里。
     */
    protected static <T> T runWithSandboxEscalationApproved(Supplier<T> action) {
        SANDBOX_ESCALATION_APPROVED.set(true);
        try {
            return action.get();
        } finally {
            SANDBOX_ESCALATION_APPROVED.remove();
        }
    }

    /**
     * 注册代码相关工具
     */
    private void registerCodeTools() {
        tools.put("create_project", new Tool(
                "create_project",
                "创建新项目结构",
                createParameters(
                        new Param("name", "string", "项目名称", true),
                        new Param("type", "string", "项目类型 (java/python/node)", true)
                ),
                args -> {
                    String name = args.get("name");
                    String type = args.get("type");
                    Path projectRoot = pathGuard.resolveSafe(name);
                    try {
                        Files.createDirectories(projectRoot);

                        switch (type.toLowerCase()) {
                            case "java" -> {
                                Files.createDirectories(projectRoot.resolve("src/main/java"));
                                Files.createDirectories(projectRoot.resolve("src/main/resources"));
                                Files.writeString(projectRoot.resolve("pom.xml"),
                                        String.format("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                                                "<project>\n" +
                                                "    <modelVersion>4.0.0</modelVersion>\n" +
                                                "    <groupId>com.example</groupId>\n" +
                                                "    <artifactId>%s</artifactId>\n" +
                                                "    <version>1.0</version>\n" +
                                                "</project>", name));
                            }
                            case "python" -> {
                                Files.createDirectories(projectRoot.resolve(name));
                                Files.writeString(projectRoot.resolve("main.py"), "# 主程序入口\n");
                                Files.writeString(projectRoot.resolve("requirements.txt"), "# 依赖列表\n");
                            }
                            case "node" -> {
                                Files.writeString(projectRoot.resolve("package.json"),
                                        String.format("{\"name\": \"%s\", \"version\": \"1.0.0\"}", name));
                            }
                        }
                        return "项目已创建: " + name + " (类型: " + type + ")";
                    } catch (Exception e) {
                        return "创建项目失败: " + e.getMessage();
                    }
                }
        ));
    }

    /**
     * 注册联网工具：web_search（多 provider 抽象）+ web_fetch（HTTP + readability）
     */
    private void registerWebTools() {
        tools.put("web_search", new Tool(
                "web_search",
                "搜索互联网，获取实时信息（最新版本、官方文档、技术资讯等）。" +
                        "支持 SerpAPI（默认）和 SearXNG（自托管）两种 provider，由 SEARCH_PROVIDER 环境变量切换。",
                createParameters(
                        new Param("query", "string", "搜索关键词，例如'Java 21 新特性'、'Spring Boot 3.3 release notes'", true),
                        new Param("top_k", "integer", "返回结果数量（默认5）", false)
                ),
                args -> webSearch(args.get("query"), parseInt(args.get("top_k"), 5))
        ));

        tools.put("web_fetch", new Tool(
                "web_fetch",
                "抓取当前顶层用户原文提供或本执行分支成功 web_search 结果发现的 URL，提取正文转 Markdown；不得使用模型猜测的 URL。" +
                        "适用静态 / SSR 页面（博客、文档、官网）；JS 渲染或防爬站会返回空正文，本期不重试。",
                createParameters(
                        new Param("url", "string", "有可信来源的完整 URL，需 http 或 https 协议", true),
                        new Param("max_chars", "integer", "返回 Markdown 最大字符数（默认 8000，超出截断）", false)
                ),
                args -> webFetch(args.get("url"), parseInt(args.get("max_chars"), DEFAULT_FETCH_MAX_CHARS))
        ));
    }

    private void registerBrowserTools() {
        tools.put("browser_connect", new Tool(
                "browser_connect",
                "当浏览器页面返回登录页、权限不足或明确需要登录态时，自动连接已允许远程调试的本机 Chrome 并复用其登录态；公开页面不要提前调用。",
                createParameters(),
                args -> browserConnector == null
                        ? "浏览器连接器未初始化，无法自动切换 shared 模式"
                        : browserConnector.connectDefault()
        ));
        tools.put("browser_disconnect", new Tool(
                "browser_disconnect",
                "完成登录态页面访问后，可切回 isolated 浏览器模式。",
                createParameters(),
                args -> browserConnector == null
                        ? "浏览器连接器未初始化，无法切回 isolated 模式"
                        : browserConnector.disconnect()
        ));
        tools.put("browser_status", new Tool(
                "browser_status",
                "查看当前浏览器 MCP 模式、autoConnect 引导和旧式 CDP 端口探活状态。",
                createParameters(),
                args -> browserConnector == null
                        ? "浏览器连接器未初始化，无法查看浏览器状态"
                        : browserConnector.status()
        ));
    }

    private void registerSkillTools() {
        tools.put("load_skill", new Tool(
                "load_skill",
                "Load full SKILL.md instructions for a skill the system has indexed (see the \"可用 Skills\" section in this system prompt). Call this when a skill's description matches the current task. Pass the exact kebab-case skill name. The full body is added to the conversation right after this call, under \"## 已加载 Skill：<name>\" — read it before deciding your next step. Don't reload the same skill twice in one session. "
                        + "The body ends with a list of files bundled with the skill (e.g. references/...); to read one, call again with the same name plus file=<that relative path> — its content is returned directly as this tool's result. read_file cannot reach skill directories.",
                createParameters(
                        new Param("name", "string", "the exact kebab-case skill name (e.g. web-access)", true),
                        new Param("file", "string", "optional: a file bundled with the skill, relative to the skill directory "
                                + "(e.g. references/cdp-cheatsheet.md). Omit to load SKILL.md itself; a directory returns its file list", false)),
                args -> {
                    String name = args.get("name");
                    if (name == null || name.isBlank()) {
                        return "load_skill 失败: name 不能为空";
                    }
                    if (skillRegistry == null) {
                        return "load_skill 失败: Skill 系统未初始化";
                    }
                    Skill skill = skillRegistry.findSkill(name);
                    if (skill == null) {
                        Skill any = skillRegistry.findAnySkill(name);
                        if (any == null) {
                            return "Skill '" + name + "' 未找到，可用 /skill list 查看可用 skill";
                        }
                        return "Skill '" + name + "' 已被禁用，可用 /skill on " + name + " 启用";
                    }
                    String file = args.get("file");
                    if (file != null && !file.isBlank()) {
                        // 第三层：附带文件直接作为工具结果返回。它是参考资料不是指引，不必像正文那样走 user 消息注入
                        return SkillFiles.read(skill, file);
                    }
                    String body = skill.body();
                    int originalLen = body == null ? 0 : body.length();
                    int max = 5 * 1024;
                    String injected = body == null ? "" : body;
                    if (injected.length() > max) {
                        injected = injected.substring(0, max)
                                + "\n\n...(skill body truncated, full content via /skill show " + name + ")";
                    }
                    // 清单拼在截断之后：正文再长，模型也得知道还有哪些文件、怎么读
                    injected += SkillFiles.listingNote(skill);
                    if (skillContextBuffer != null) {
                        skillContextBuffer.push(name, injected);
                    }
                    return "已加载 skill '" + name + "' 的完整指引（" + originalLen
                            + " bytes），紧接着会以 \"## 已加载 Skill：" + name + "\" 段出现在对话里，读完再决定下一步。";
                }
        ));
    }

    private void registerMemoryTools() {
        tools.put("save_memory", new Tool(
                "save_memory",
                "你判断信息具有跨会话复用价值时，可以主动调用，把精炼的稳定事实或长期偏好写入长期记忆，"
                        + "无需用户明确说“保存”“记住”，也不必为保存本身额外询问确认；用户明确要求保存时也应调用。"
                        + "写入前先判断它属于哪一类（type），不属于任何一类就不要存。"
                        + "不要保存仓库本身已经记录的东西——代码结构、过往修复、git 历史、PAI.md 里已有的规则；"
                        + "用户要求保存这类内容时，先问清楚哪一点是不显然的，只存那一点。"
                        + "存之前先对照长期记忆索引：和某条说的是同一件事、只是说法变了（版本、配置、偏好改了，或之前记错了），"
                        + "用 replaces 带上那条的 id 更新它，不要新增一条和它矛盾的；同一件事索引里有好几条时一起列进 replaces 合并。"
                        + "确认是新事实就把 replaces 设为 none；不给 replaces 时如果已有相近条目，这次不会写入，会把候选列回来让你判断。"
                        + "相对时间要换成绝对日期（“上周”写成具体日期）。"
                        + "不要保存一次性任务请求、临时文件名或模型猜测。",
                createParameters(
                        new Param("fact", "string", "要长期保存的稳定事实或用户偏好，必须精炼、可跨会话复用", true),
                        new Param("type", "string",
                                "记忆类型：user（用户是谁：角色、专长、长期偏好）/ "
                                        + "feedback（用户对你该怎么工作的指导，必须在内容里写上为什么）/ "
                                        + "project（进行中的工作、目标、约束，且无法从代码或 git 历史推导）/ "
                                        + "reference（外部资源指针：URL、看板、工单）。缺省时新增按 project，更新沿用原条目的类型", false),
                        new Param("scope", "string", "记忆作用域：project 或 global。新增默认 project，跨项目长期偏好才用 global；更新时不给就沿用原条目的", false),
                        new Param("summary", "string", "一行摘要，用于长期记忆索引。fact 较长时给，短事实可省略", false),
                        new Param("replaces", "string",
                                "这条事实取代的已有记忆 id，照抄索引里反引号内的内容，多个用英文逗号分隔："
                                        + "第一条原地更新（旧内容留在修订历史里），其余合并进来后删除。"
                                        + "确认是一条新事实时填 none", false)
                ),
                args -> {
                    String fact = args.get("fact");
                    if (fact == null || fact.isBlank()) {
                        return "保存长期记忆失败: fact 不能为空";
                    }
                    if (memorySaver == null) {
                        return "保存长期记忆失败: 记忆保存器未初始化";
                    }
                    String normalized = fact.trim();
                    String scope = blankToNull(args.get("scope"));
                    String result = memorySaver.save(normalized, scope, blankToNull(args.get("summary")),
                            blankToNull(args.get("type")), blankToNull(args.get("replaces")));
                    if (result != null && !result.isBlank()) {
                        return result;
                    }
                    return "💾 已保存到长期记忆(" + normalizeMemoryScope(scope) + "): " + normalized;
                }
        ));
    }

    private void registerRecallMemoryTool() {
        tools.put(RECALL_MEMORY_TOOL, new Tool(
                RECALL_MEMORY_TOOL,
                "按 id 取长期记忆全文。system prompt 里的「长期记忆索引」列出了每条记忆的 id，"
                        + "短条目已含完整内容不必再取；只有标 [需展开] 的才需要调这个工具。"
                        + "索引末尾提示还有未列出的条目时，用 query 参数按关键词搜索。"
                        + "ids 和 query 至少给一个。",
                createParameters(
                        new Param("ids", "string", "记忆 id，多个用英文逗号分隔，照抄索引里反引号内的内容", false),
                        new Param("query", "string", "关键词，用于搜索索引中未列出的记忆", false)
                ),
                args -> {
                    MemoryRecaller recaller = this.memoryRecaller;
                    if (recaller == null) {
                        return "读取长期记忆失败: 记忆读取器未初始化";
                    }
                    String ids = args.get("ids");
                    String query = args.get("query");
                    boolean hasIds = ids != null && !ids.isBlank();
                    boolean hasQuery = query != null && !query.isBlank();
                    if (!hasIds && !hasQuery) {
                        return "读取长期记忆失败: ids 和 query 至少提供一个";
                    }
                    if (hasIds) {
                        List<String> idList = Arrays.stream(ids.split(","))
                                .map(String::trim)
                                .filter(id -> !id.isEmpty())
                                .toList();
                        String result = recaller.recallByIds(idList);
                        if (result != null && !result.isBlank()) {
                            return result;
                        }
                        // id 全都没命中时不直接失败：模型可能抄错 id，用同一批字面量做一次关键词兜底
                        if (!hasQuery) {
                            return "未找到对应的长期记忆: " + ids;
                        }
                    }
                    String result = recaller.recallByQuery(query);
                    return result == null || result.isBlank()
                            ? "未找到匹配的长期记忆: " + query
                            : result;
                }
        ));
    }

    private void registerSnapshotTools() {
        tools.put("revert_turn", new Tool(
                "revert_turn",
                "恢复到 Side-Git 记录的最近第 N 个 pre-turn 快照。会先记录 pre-restore 快照；属于高危写入操作，必须经 HITL 审批。",
                createParameters(new Param("offset", "integer", "要恢复的 pre-turn 快照序号，1 表示最近一次任务开始前", false)),
                args -> {
                    int offset = parseInt(args.get("offset"), 1);
                    try {
                        RestoreResult result = snapshotService.restorePreTurn(Math.max(1, offset));
                        return result.formatForCli();
                    } catch (Exception e) {
                        return "恢复快照失败: " + e.getMessage();
                    }
                }
        ));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int parseInt(String value, int fallback) {
        if (value == null || value.isBlank()) return fallback;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private static boolean parseBoolean(String value, boolean fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return "true".equalsIgnoreCase(value.trim()) || "1".equals(value.trim())
                || "yes".equalsIgnoreCase(value.trim());
    }

    private static String normalizeGlob(String pattern) {
        String normalized = pattern == null ? "**/*" : pattern.replace('\\', '/').trim();
        if (normalized.isEmpty()) {
            return "**/*";
        }
        if (!normalized.contains("/") && !normalized.startsWith("**")) {
            return "**/" + normalized;
        }
        return normalized;
    }

    private static String normalizeFileNameGlob(String pattern) {
        String normalized = pattern == null ? "*" : pattern.replace('\\', '/').trim();
        if (normalized.isEmpty()) {
            return "*";
        }
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    private static final class SearchFileVisitor extends SimpleFileVisitor<Path> {
        private final Path projectRoot;
        private final java.util.function.Consumer<Path> fileConsumer;

        private SearchFileVisitor(Path projectRoot, java.util.function.Consumer<Path> fileConsumer) {
            this.projectRoot = projectRoot;
            this.fileConsumer = fileConsumer;
        }

        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
            String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
            if (!dir.equals(projectRoot) && SEARCH_EXCLUDED_DIRS.contains(name)) {
                return FileVisitResult.SKIP_SUBTREE;
            }
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            fileConsumer.accept(file);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException exc) {
            return FileVisitResult.CONTINUE;
        }
    }

    private synchronized SearchProvider searchProvider() {
        if (searchProvider == null) {
            searchProvider = SearchProviderFactory.create();
        }
        return searchProvider;
    }

    void setSearchProvider(SearchProvider searchProvider) {
        this.searchProvider = Objects.requireNonNull(searchProvider, "searchProvider");
    }

    private synchronized WebFetcher webFetcher() {
        if (webFetcher == null) {
            webFetcher = new WebFetcher();
        }
        return webFetcher;
    }

    private synchronized HtmlExtractor htmlExtractor() {
        if (htmlExtractor == null) {
            htmlExtractor = new HtmlExtractor();
        }
        return htmlExtractor;
    }

    private synchronized NetworkPolicy networkPolicy() {
        if (networkPolicy == null) {
            networkPolicy = new NetworkPolicy();
        }
        return networkPolicy;
    }

    String webSearch(String query, int topK) {
        return webSearchOutput(query, topK).text();
    }

    private ToolOutput webSearchOutput(String query, int topK) {
        if (query == null || query.isBlank()) {
            return ToolOutput.failure("搜索关键词不能为空");
        }
        if (shouldPreferStepSearch() && tools.containsKey(STEP_SEARCH_TOOL)) {
            ObjectNode args = mapper.createObjectNode();
            args.put("query", query.trim());
            putIfStepToolAccepts(STEP_SEARCH_TOOL, args, topK,
                    "top_k", "topK", "max_results", "num_results", "limit", "count");
            ToolOutput output = executeToolOutput(STEP_SEARCH_TOOL, args.toString());
            if (isUsableMcpOutput(output)) {
                // StepSearch currently returns unstructured MCP prose. Keep it
                // useful as search text, but do not mint URL authority from it.
                return ToolOutput.text(
                        "🔍 [StepSearch] " + query.trim() + "\n\n" + output.text().trim());
            }
        }
        // 配了智谱 Coding Plan 的搜索 MCP 就优先走它：额度算在套餐里，而内置的智谱搜索 API
        // 按次扣账户余额，只订了套餐的用户那条路一直是 1113 余额不足。走不通（报错、格式不对）才退回 provider。
        String searchPrimeTool = searchPrimeToolName();
        if (searchPrimeTool != null && !searchPrimeCoolingDown()) {
            ObjectNode args = mapper.createObjectNode();
            args.put("search_query", query.trim());
            // 不走 executeToolOutput：HitlToolRegistry 覆写了它，每次搜索都会弹 MCP 审批。
            // 这里参数是固定的只读搜索，和内置 web_search 本身一样不需要审批。
            ToolOutput output = callSearchPrime(searchPrimeTool, args.toString());
            List<SearchResult> results = output.successful()
                    ? WebSearchPrimeResults.parse(output.text())
                    : null;
            if (results != null) {
                if (topK > 0 && results.size() > topK) {
                    results = results.subList(0, topK);
                }
                return searchResultOutput("智谱 Coding Plan", query, results);
            }
            if (CancellationContext.isCancelled() || Thread.currentThread().isInterrupted()) {
                return ToolOutput.failure("用户取消了此次工具调用");
            }
            long cooldownSeconds = positiveSecondsProperty(
                    SEARCH_PRIME_COOLDOWN_PROPERTY, DEFAULT_SEARCH_PRIME_COOLDOWN_SECONDS);
            searchPrimeSkipUntilNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(cooldownSeconds);
            log.warn("web_search_prime unusable, falling back to search provider and skipping it for {}s: {}",
                    cooldownSeconds,
                    output.text() == null ? "" : output.text().lines().findFirst().orElse(""));
        }
        SearchProvider provider = searchProvider();
        if (!provider.isReady()) {
            return ToolOutput.failure("⚠️ " + provider.unavailableHint());
        }
        try {
            return searchResultOutput(provider.name(), query, provider.search(query.trim(), topK));
        } catch (Exception e) {
            return ToolOutput.failure("搜索失败 (" + provider.name() + "): " + e.getMessage());
        }
    }

    /** 结构化搜索结果里的链接才授信，见 {@code TurnToolPolicy}。 */
    private ToolOutput searchResultOutput(String providerName, String query, List<SearchResult> results) {
        List<String> discoveredUrls = results == null
                ? List.of()
                : results.stream()
                .map(SearchResult::url)
                .filter(ToolRegistry::isHttpUrl)
                .distinct()
                .toList();
        return ToolOutput.discovered(formatSearchResults(providerName, query, results), discoveredUrls);
    }

    /**
     * 执行一个工具并在它跑完的那一刻记日志、回调。按工具记耗时：并行一批里卡住的是哪一个，
     * 以前日志只有「Executing N tool calls」和下一轮的请求，看不出来。
     */
    private ToolExecutionResult runInvocation(ToolInvocation invocation, Consumer<ToolExecutionResult> onFinished) {
        long startedAt = System.nanoTime();
        // hook 包在审批外面：PreToolUse 先跑，拦下的调用不弹审批框；子类（HITL / 微信）的审批和策略检查
        // 都在 executeToolOutput 里，hook 只能多拦，不能替用户放行。
        HookRunner hookRunner = hooks;
        HookResult pre = CancellationContext.isCancelled()
                ? HookResult.NONE
                : hookRunner.preToolUse(invocation.name(), invocation.id(), invocation.argumentsJson());
        ToolOutput output;
        String hookNote = "";
        if (pre.blocked()) {
            output = hookDenied(hookRunner, invocation, pre.reason(), startedAt);
        } else {
            output = executeToolOutput(invocation.name(), invocation.argumentsJson());
            hookNote = HookPrompts.toolNote(HookEvent.PRE_TOOL_USE, pre.context());
            // 和 Claude Code 一样只在成功后触发：被拒绝、被跳过、执行失败的调用没有「执行后」可言
            if (output != null && output.successful() && !CancellationContext.isCancelled()) {
                HookResult post = hookRunner.postToolUse(invocation.name(), invocation.id(),
                        invocation.argumentsJson(), output.text(), true);
                hookNote = joinHookNotes(hookNote, postToolUseNote(post));
            }
        }
        ToolExecutionResult result = ToolExecutionResult.completed(invocation, output, elapsedMillis(startedAt))
                .withHookNote(hookNote);
        log.info("Tool finished: {} elapsedMs={} successful={}",
                invocation.name(), result.elapsedMillis(), result.successful());
        if (onFinished != null) {
            try {
                onFinished.accept(result);
            } catch (RuntimeException e) {
                log.warn("Tool finished callback failed for {}", invocation.name(), e);
            }
        }
        return result;
    }

    /** PreToolUse 拦下：工具不执行，原因作为失败结果回给模型；危险工具和策略拒绝一样记审计。 */
    private ToolOutput hookDenied(HookRunner hookRunner, ToolInvocation invocation, String reason, long startNanos) {
        String name = invocation.name();
        if (shouldAudit(name)) {
            auditLog.record(AuditLog.AuditEntry.denyByHook(
                    name, invocation.argumentsJson(), reason, elapsedMillis(startNanos)));
        }
        log.info("PreToolUse hook 拦下工具调用: tool={}, reason={}", name, reason);
        hookRunner.notifyUser("🪝 PreToolUse hook 拦下了 " + name + "：" + firstLineOf(reason));
        return ToolOutput.failure("🪝 PreToolUse hook 拒绝执行 " + name + "：" + reason);
    }

    /** PostToolUse 的 block 是反馈不是拦截：工具已经执行完了，原因和补充上下文一起交给模型。 */
    private static String postToolUseNote(HookResult post) {
        if (post.blocked()) {
            String feedback = post.hasContext() ? post.reason() + "\n\n" + post.context() : post.reason();
            return HookPrompts.toolNote(HookEvent.POST_TOOL_USE, feedback);
        }
        return HookPrompts.toolNote(HookEvent.POST_TOOL_USE, post.context());
    }

    private static String joinHookNotes(String first, String second) {
        if (first == null || first.isBlank()) {
            return second == null ? "" : second;
        }
        if (second == null || second.isBlank()) {
            return first;
        }
        return first + "\n\n" + second;
    }

    private static String firstLineOf(String text) {
        String value = text == null ? "" : text.strip();
        int newline = value.indexOf('\n');
        String line = newline < 0 ? value : value.substring(0, newline);
        return line.length() <= 200 ? line : line.substring(0, 199) + "…";
    }

    /**
     * 模型不能写 hook 配置：里面的命令会在下次启动时以用户身份、在沙箱外自动执行。
     * 沙箱里的命令本来就写不了 {@code .paicli}，这里把 write_file / edit_file 也堵上，所有入口都生效。
     * 比较时不分大小写并核对是否同一个文件：macOS 默认文件系统不区分大小写，{@code .PAICLI/Hooks.json} 也是它。
     * 目标路径来自 {@link PathGuard#resolveSafe}，是解析过符号链接的真实路径（macOS 上 /var 是 /private/var），
     * 所以配置文件的位置也要用它解析一遍再比，只按字面拼出来的路径对不上。
     */
    private void rejectHookConfigWrite(Path target) {
        if (target == null) {
            return;
        }
        Path candidate = target.toAbsolutePath().normalize();
        List<Path> hookConfigs = new ArrayList<>(2);
        hookConfigs.add(HookConfigLoader.projectConfigPath(Path.of(projectPath)));
        try {
            hookConfigs.add(pathGuard.resolveSafe(".paicli/" + HookConfigLoader.FILE_NAME));
        } catch (PolicyException ignored) {
            // .paicli 指向项目外时，写它本来就会被 PathGuard 当越界拦下
        }
        for (Path hookConfig : hookConfigs) {
            if (candidate.toString().equalsIgnoreCase(hookConfig.toString()) || sameExistingFile(candidate, hookConfig)) {
                throw new PolicyException("hook 配置（.paicli/hooks.json）里的命令会在下次启动时自动执行，"
                        + "只能由用户手动修改，模型不能写入。需要改 hook 时，把要写的内容告诉用户");
            }
        }
    }

    private static boolean sameExistingFile(Path a, Path b) {
        try {
            return Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b);
        } catch (IOException e) {
            return false;
        }
    }

    private String searchPrimeToolName() {
        return mcpTools.keySet().stream()
                .filter(WebSearchPrimeResults::isSearchPrimeTool)
                .sorted()
                .findFirst()
                .orElse(null);
    }

    private boolean searchPrimeCoolingDown() {
        long skipUntil = searchPrimeSkipUntilNanos;
        return skipUntil != 0 && System.nanoTime() - skipUntil < 0;
    }

    /**
     * 在独立线程里调搜索 MCP，最多等 {@value #SEARCH_PRIME_TIMEOUT_PROPERTY} 秒。
     *
     * <p>超时后不陪 MCP 等满它自己的 60 秒：那个线程是守护线程，留给它自己超时收场，结果丢弃，这里直接退回 provider。
     * 每次新建线程而不用线程池：取消标记和模型上下文都是 InheritableThreadLocal，
     * 池里复用的线程带着的是创建它那一轮的值。</p>
     */
    private ToolOutput callSearchPrime(String toolName, String argumentsJson) {
        long timeoutSeconds = positiveSecondsProperty(
                SEARCH_PRIME_TIMEOUT_PROPERTY, DEFAULT_SEARCH_PRIME_TIMEOUT_SECONDS);
        FutureTask<ToolOutput> task = new FutureTask<>(() -> executeToolOutputUncapped(toolName, argumentsJson));
        Thread thread = new Thread(task, "paicli-search-prime");
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            return ToolOutput.failure("搜索 MCP " + timeoutSeconds + " 秒内没有响应");
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            return ToolOutput.failure("用户取消了此次工具调用");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return ToolOutput.failure("搜索 MCP 调用失败: " + cause.getMessage());
        }
    }

    private static long positiveSecondsProperty(String property, long defaultValue) {
        String raw = System.getProperty(property);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static boolean isHttpUrl(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            java.net.URI uri = java.net.URI.create(value.trim());
            return ("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void runPostEditLspHook(String displayPath, Path safePath) {
        try {
            if (lspManager != null) {
                lspManager.runPostEditLspHook(displayPath, safePath);
            }
        } catch (Exception ignored) {
            // LSP 诊断是 post-edit 辅助信号，失败不能影响工具主结果。
        }
    }

    private String formatSearchResults(String providerName, String query, List<SearchResult> results) {
        if (results == null || results.isEmpty()) {
            return "🔍 [" + providerName + "] " + query + "\n\n未找到相关结果。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("🔍 [").append(providerName).append("] ").append(query).append("\n\n");
        for (SearchResult r : results) {
            sb.append(r.position()).append(". ").append(r.title()).append("\n");
            if (!r.snippet().isBlank()) {
                String snippet = r.snippet();
                if (snippet.length() > 200) {
                    snippet = snippet.substring(0, 200) + "...";
                }
                sb.append("   ").append(snippet).append("\n");
            }
            if (!r.url().isBlank()) {
                sb.append("   🔗 ").append(r.url());
                if (!r.source().isBlank()) {
                    sb.append("  (").append(r.source()).append(")");
                }
                sb.append("\n");
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    String webFetch(String url, int maxChars) {
        if (url == null || url.isBlank()) {
            return "URL 不能为空";
        }
        NetworkPolicy policy = networkPolicy();
        String denyReason = policy.checkUrl(url);
        if (denyReason != null) {
            return "❌ 网络访问被拒绝: " + denyReason;
        }
        String rateReason = policy.acquire();
        if (rateReason != null) {
            return "❌ " + rateReason;
        }
        if (shouldPreferStepSearch() && tools.containsKey(STEP_FETCH_TOOL)) {
            ObjectNode args = mapper.createObjectNode();
            args.put("url", url.trim());
            putIfStepToolAccepts(STEP_FETCH_TOOL, args, maxChars,
                    "max_chars", "maxChars", "limit", "max_length", "maxLength");
            ToolOutput output = executeToolOutput(STEP_FETCH_TOOL, args.toString());
            if (isUsableMcpOutput(output)) {
                return "🌐 [StepSearch] 抓取: " + url.trim() + "\n\n" + output.text().trim();
            }
        }

        try {
            // 每一跳都重新过 NetworkPolicy：公网地址 302 到内网 / 云元数据地址是经典 SSRF 绕过
            WebFetcher.RawResponse raw = webFetcher().fetch(url.trim(), policy::checkUrl);
            HtmlExtractor.Extracted extracted = htmlExtractor().extract(raw.body(), raw.url());
            String markdown = extracted.markdown();
            int originalLength = markdown.length();
            boolean truncated = false;
            if (maxChars > 0 && markdown.length() > maxChars) {
                markdown = markdown.substring(0, maxChars);
                truncated = true;
            }
            FetchResult result = FetchResult.ok(raw.url(), extracted.title(), markdown, originalLength, truncated);
            if (raw.redirects().isEmpty()) {
                return formatFetchResult(result);
            }
            // 落地页不是请求的那个地址时要说清楚：内容来自最终地址，最终地址本身不因此变成可信 URL
            return "↪️ 已从 " + url.trim() + " 重定向到 " + raw.url() + "\n\n" + formatFetchResult(result);
        } catch (Exception e) {
            return "抓取失败: " + e.getMessage();
        }
    }

    private boolean shouldPreferStepSearch() {
        // 作用域绑定优先：子 Agent 可能跑在和主 Agent 不同的模型上，
        // 此时 currentProvider / currentModel 两个字段代表的是最后一个构造的 Agent，不是正在执行的这个。
        ModelContext.Binding scoped = ModelContext.current();
        String provider = scoped == null ? currentProvider : scoped.provider();
        String model = scoped == null ? currentModel : scoped.model();
        return "step".equals(provider) && model.startsWith("step-3.7-flash");
    }

    private void putIfStepToolAccepts(String toolName, ObjectNode args, int value, String... names) {
        if (value <= 0 || names == null || names.length == 0) {
            return;
        }
        McpRegisteredTool tool = mcpTools.get(toolName);
        JsonNode properties = tool == null ? null : tool.descriptor().inputSchema().path("properties");
        if (properties == null || !properties.isObject()) {
            return;
        }
        for (String name : names) {
            if (properties.has(name)) {
                args.put(name, value);
                return;
            }
        }
    }

    private boolean isUsableMcpOutput(ToolOutput output) {
        if (output == null || !output.successful()
                || output.text() == null || output.text().isBlank()) {
            return false;
        }
        String text = output.text().trim();
        return !text.startsWith("[HITL]")
                && !text.startsWith("🛡️")
                && !text.startsWith("工具执行失败")
                && !text.startsWith("未知工具")
                && !text.startsWith("MCP 工具返回错误");
    }

    private String formatFetchResult(FetchResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("🌐 抓取: ").append(result.url()).append("\n");
        if (!result.title().isBlank()) {
            sb.append("📄 标题: ").append(result.title()).append("\n");
        }
        if (result.bodyEmpty()) {
            sb.append("\n⚠️ ").append(result.hint()).append("\n");
            return sb.toString();
        }
        sb.append("📏 正文 ").append(result.contentLength()).append(" 字符");
        if (result.truncated()) {
            sb.append("（已截断）");
        }
        sb.append("\n\n---\n\n");
        sb.append(result.markdown());
        return sb.toString();
    }

    /**
     * 创建参数定义
     */
    private JsonNode createParameters(Param... params) {
        ObjectNode parameters = mapper.createObjectNode();
        parameters.put("type", "object");
        ObjectNode properties = parameters.putObject("properties");
        ArrayNode required = parameters.putArray("required");

        for (Param param : params) {
            ObjectNode prop = properties.putObject(param.name());
            prop.put("type", param.type());
            prop.put("description", param.description());
            if (param.required()) {
                required.add(param.name());
            }
        }

        return parameters;
    }

    /**
     * 获取所有工具定义（用于LLM）
     */
    public List<com.paicli.llm.LlmClient.Tool> getToolDefinitions() {
        // 按名字排序：工具定义在提示词缓存前缀的最前面，顺序一变整段缓存失效，
        // 而 ConcurrentHashMap 的遍历顺序没有保证（扩容、MCP 增删工具后都可能重排）。
        return tools.values().stream()
                .sorted(Comparator.comparing(Tool::name))
                .map(t -> new com.paicli.llm.LlmClient.Tool(t.name(), t.description(), t.parameters()))
                .toList();
    }

    /**
     * 注册一个 MCP 工具到 ToolRegistry。
     *
     * @param descriptor 工具描述（含 namespacedName 如 mcp__filesystem__read_file）
     * @param invoker    工具执行器：输入 JSON 参数字符串，输出给 LLM 看的字符串结果。
     *                   typically lambda 在内部调用 McpClient.callTool 并处理异常 → 字符串。
     */
    public synchronized void registerMcpTool(McpToolDescriptor descriptor, Function<String, String> invoker) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(invoker, "invoker");
        registerMcpToolOutput(descriptor, args -> ToolOutput.text(invoker.apply(args)));
    }

    public synchronized void registerMcpToolOutput(McpToolDescriptor descriptor, Function<String, ToolOutput> invoker) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(invoker, "invoker");
        String toolName = descriptor.namespacedName();
        McpRegisteredTool registered = new McpRegisteredTool(descriptor, invoker);
        mcpTools.put(toolName, registered);
        if (WebSearchPrimeResults.isSearchPrimeTool(toolName)) {
            // /mcp restart 之后重新注册：用户已经处理过它，不必等冷却结束才再试
            searchPrimeSkipUntilNanos = 0;
        }
        tools.put(toolName, new Tool(
                toolName,
                mcpDescription(descriptor),
                descriptor.inputSchema(),
                args -> "MCP 工具不应通过 Map<String,String> 入口执行"
        ));
    }

    public synchronized void unregisterMcpTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return;
        }
        mcpTools.remove(toolName);
        tools.remove(toolName);
    }

    public synchronized void replaceMcpToolsForServer(String serverName, List<McpToolDescriptor> newTools,
                                                      Function<McpToolDescriptor, Function<String, String>> invokerFactory) {
        replaceMcpToolOutputsForServer(serverName, newTools,
                descriptor -> args -> ToolOutput.text(invokerFactory.apply(descriptor).apply(args)));
    }

    public synchronized void replaceMcpToolOutputsForServer(String serverName, List<McpToolDescriptor> newTools,
                                                            Function<McpToolDescriptor, Function<String, ToolOutput>> invokerFactory) {
        Objects.requireNonNull(serverName, "serverName");
        Objects.requireNonNull(newTools, "newTools");
        Objects.requireNonNull(invokerFactory, "invokerFactory");
        String prefix = "mcp__" + serverName + "__";
        List<String> existing = mcpTools.keySet().stream()
                .filter(name -> name.startsWith(prefix))
                .toList();
        for (String toolName : existing) {
            mcpTools.remove(toolName);
            tools.remove(toolName);
        }
        for (McpToolDescriptor descriptor : newTools) {
            registerMcpToolOutput(descriptor, invokerFactory.apply(descriptor));
        }
    }

    /** 只取文本的便捷入口。final：子类改行为一律重写 {@link #executeToolOutput}，避免两个入口各走各的。 */
    public final String executeTool(String name, String argumentsJson) {
        return executeToolOutput(name, argumentsJson).text();
    }

    /**
     * 执行工具调用
     *
     * 危险工具（write_file / edit_file / execute_command / create_project）会写一行审计：
     * - 策略拦截（PathGuard / CommandGuard / 文件大小上限）→ deny
     * - 普通异常 → error
     * - 其他情况 → allow（仅表示工具调用真的发生过，工具内部的业务错误仍以返回字符串呈现给 LLM）
     */
    /**
     * 工具执行的统一出口，所有内置工具和 MCP 工具都必经这里。
     *
     * <p>在这一层做字符兜底，而不是在各个工具实现里：动态注册的 {@code mcp__*} 没法逐个补，
     * 新增工具也总会忘。各工具自己的精细上限仍然先生效，兜底只在它们没管住时兜。</p>
     */
    public ToolOutput executeToolOutput(String name, String argumentsJson) {
        return capToolResult(name, executeToolOutputUncapped(name, argumentsJson));
    }

    /**
     * 超出全局预算时截断，并把「被截断了、怎么拿剩下的」<b>写给模型看</b>。
     *
     * <p>不写提示的话模型会把截断后的内容当成完整结果——这类静默降级比报错难发现得多。</p>
     */
    private ToolOutput capToolResult(String name, ToolOutput output) {
        if (output == null) {
            return ToolOutput.text("");
        }
        String text = output.text();
        if (text == null || text.length() <= MAX_TOOL_RESULT_CHARS) {
            return output;
        }
        String capped = text.substring(0, MAX_TOOL_RESULT_CHARS)
                + "\n\n...(工具 " + name + " 的结果超过全局预算 " + MAX_TOOL_RESULT_CHARS
                + " 字符，已截断，原长度 " + text.length()
                + "。请缩小查询范围或分批获取，不要把这份结果当作完整内容)";
        log.warn("Tool result exceeded global budget: tool={}, length={}, capped={}",
                name, text.length(), MAX_TOOL_RESULT_CHARS);
        return new ToolOutput(capped, output.imageParts(), output.successful(), output.discoveredUrls());
    }

    private ToolOutput executeToolOutputUncapped(String name, String argumentsJson) {
        if (CancellationContext.isCancelled()) {
            return ToolOutput.failure("用户取消了此次工具调用");
        }
        Tool tool = tools.get(name);
        if (tool == null) {
            return ToolOutput.failure("未知工具: " + name);
        }

        boolean shouldAudit = shouldAudit(name);
        long start = System.nanoTime();
        BrowserAuditMetadata auditMetadata = null;

        try {
            McpRegisteredTool mcpTool = mcpTools.get(name);
            if (mcpTool != null) {
                BrowserCheckResult browserCheck = checkBrowserTool(name, argumentsJson, false);
                auditMetadata = browserCheck.metadata();
                if (browserCheck.blocked()) {
                    throw new PolicyException(browserCheck.reason());
                }
                ToolOutput output = mcpTool.invoker().apply(argumentsJson);
                if (output == null) {
                    output = ToolOutput.text("");
                }
                output = classifyOutput(output);
                if (output.successful() && WebSearchPrimeResults.isSearchPrimeTool(name)) {
                    // 模型直接调这个 MCP 时，结果里的 link 同样按结构化搜索结果授信，
                    // 否则搜到的链接接着 web_fetch 会被 UNGROUNDED_URL 拒绝
                    List<SearchResult> primeResults = WebSearchPrimeResults.parse(output.text());
                    if (primeResults != null && !primeResults.isEmpty()) {
                        output = new ToolOutput(output.text(), output.imageParts(), true,
                                primeResults.stream().map(SearchResult::url)
                                        .filter(ToolRegistry::isHttpUrl).distinct().toList());
                    }
                }
                if (browserGuard != null) {
                    String rawText = output.text();
                    browserGuard.applyAfterExecution(
                            name, argumentsJson, rawText, output.successful());
                    String safeText = browserGuard.sanitizeResult(
                            name, argumentsJson, rawText, output.successful());
                    if (!safeText.equals(rawText)) {
                        output = new ToolOutput(
                                safeText,
                                output.imageParts(),
                                output.successful(),
                                output.discoveredUrls());
                    }
                }
                if (shouldAudit) {
                    auditLog.record(AuditLog.AuditEntry.allow(name, argumentsJson, elapsedMillis(start), auditMetadata));
                }
                return output;
            }

            Map<String, String> argMap = parseArguments(argumentsJson);
            ToolOutput output = "web_search".equals(name)
                    ? webSearchOutput(argMap.get("query"), parseInt(argMap.get("top_k"), 5))
                    : classifyTextOutput(tool.executor().execute(argMap));
            if (shouldAudit) {
                auditLog.record(AuditLog.AuditEntry.allow(name, argumentsJson, elapsedMillis(start), auditMetadata));
            }
            return output;
        } catch (PolicyException e) {
            return policyDenied(name, argumentsJson, e.getMessage(), start, auditMetadata);
        } catch (Exception e) {
            if (shouldAudit) {
                auditLog.record(AuditLog.AuditEntry.error(
                        name, argumentsJson, e.getMessage(), elapsedMillis(start), auditMetadata));
            }
            return ToolOutput.failure("工具执行失败: " + e.getMessage());
        }
    }

    private static ToolOutput classifyTextOutput(String text) {
        return looksLikeFailureText(text) ? ToolOutput.failure(text) : ToolOutput.text(text);
    }

    private static ToolOutput classifyOutput(ToolOutput output) {
        if (output == null) {
            return ToolOutput.text("");
        }
        if (!output.successful() || !looksLikeFailureText(output.text())) {
            return output;
        }
        return ToolOutput.failure(output.text(), output.imageParts());
    }

    private static boolean looksLikeFailureText(String text) {
        if (text == null) {
            return false;
        }
        String value = text.stripLeading();
        return value.startsWith("🛡️")
                || value.startsWith("❌")
                || value.startsWith("[HITL]")
                || value.startsWith("用户取消了")
                || value.startsWith("工具执行失败")
                || value.startsWith("工具执行超时")
                || value.startsWith("未知工具")
                || value.startsWith("MCP 工具返回错误")
                || value.startsWith("MCP 工具调用失败")
                || value.startsWith("搜索关键词不能为空")
                || value.startsWith("搜索失败")
                || value.startsWith("抓取失败")
                || value.startsWith("URL 不能为空")
                || value.startsWith("⚠️ 搜索")
                || value.startsWith("浏览器连接器未初始化")
                || value.startsWith("修改文件失败");
    }

    protected BrowserCheckResult checkBrowserTool(String name, String argumentsJson, boolean previewOnly) {
        if (browserGuard == null || !BrowserGuard.isChromeTool(name)) {
            return BrowserCheckResult.allow(null);
        }
        return browserGuard.check(name, argumentsJson, !previewOnly);
    }

    /**
     * 审批前的策略预检：注定会被 PathGuard / CommandGuard 拒掉的调用，直接返回和执行时同样的拒绝结果，
     * 不弹审批框——否则用户点了同意照样执行不了，还会以为自己授权过。
     *
     * <p>只是体验优化，不是安全边界，执行时的检查原样保留：审批时用户可以改参数（{@code [m]}），
     * HITL 关闭、全部放行、微信 / Runtime API 也都不经过这里。预检拒绝时直接返回、不碰执行器，
     * 所以哪天它和执行时的检查对不上，后果只是退回「先弹窗再被拒」或多拒一次，不会变成没审批就执行。</p>
     *
     * @return null 表示放行、交给审批（参数解析失败之类也放行，由执行路径照原样报错）；
     *         否则是已经写过审计的拒绝结果
     */
    protected ToolOutput precheckPolicy(String name, String argumentsJson) {
        long start = System.nanoTime();
        try {
            Map<String, String> args = parseArguments(argumentsJson);
            switch (name) {
                case "execute_command" -> checkCommandPolicy(args.get("command"));
                case "write_file" -> {
                    checkWriteSize(args.get("content"));
                    rejectHookConfigWrite(pathGuard.resolveSafe(args.get("path")));
                }
                case "edit_file" -> rejectHookConfigWrite(pathGuard.resolveSafe(args.get("path")));
                case "create_project" -> pathGuard.resolveSafe(args.get("name"));
                default -> {
                }
            }
            return null;
        } catch (PolicyException e) {
            return policyDenied(name, argumentsJson, e.getMessage(), start, null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 预检和执行共用同一份参数解析，两边看到的值才一致。 */
    private Map<String, String> parseArguments(String argumentsJson) throws IOException {
        JsonNode args = mapper.readTree(argumentsJson);
        Map<String, String> argMap = new HashMap<>();
        args.fields().forEachRemaining(entry ->
                argMap.put(entry.getKey(), entry.getValue().asText()));
        return argMap;
    }

    /**
     * 抛 PolicyException 让外层统一写 audit 并格式化拒绝消息，
     * 命令围栏与路径围栏的拒绝路径走同一个出口。
     */
    private static void checkCommandPolicy(String command) {
        String denyReason = CommandGuard.check(command);
        if (denyReason != null) {
            throw new PolicyException(denyReason);
        }
    }

    private static void checkWriteSize(String content) {
        int contentBytes = content == null ? 0 : content.getBytes(StandardCharsets.UTF_8).length;
        if (contentBytes > MAX_WRITE_FILE_BYTES) {
            throw new PolicyException("写入内容 " + contentBytes + " 字节超过 "
                    + (MAX_WRITE_FILE_BYTES / 1024 / 1024) + "MB 上限");
        }
    }

    private ToolOutput policyDenied(String name, String argumentsJson, String reason, long startNanos,
                                    BrowserAuditMetadata auditMetadata) {
        if (shouldAudit(name)) {
            auditLog.record(AuditLog.AuditEntry.denyByPolicy(
                    name, argumentsJson, reason, elapsedMillis(startNanos), auditMetadata));
        }
        return ToolOutput.failure("🛡️ 策略拒绝: " + reason);
    }

    public AuditLog getAuditLog() {
        return auditLog;
    }

    /**
     * 执行同一轮 LLM 返回的多个工具调用。
     *
     * 结果按传入顺序返回，调用方可以安全地按原 tool_call 顺序回灌消息历史。
     * 含浏览器工具的批次按原顺序串行，避免同一浏览器会话内的页面状态互相覆盖；
     * 其余批次并行执行，超时后取消未完成任务，已完成工具不受影响。
     */
    public final List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
        return executeTools(invocations, null);
    }

    /**
     * 同 {@link #executeTools(List)}，每个工具跑完时（不是整批结束时）回调 {@code onFinished}。
     * 回调在执行工具的线程上发生，并行时会并发调用；超时被取消的工具不回调。
     *
     * <p>这是真正的执行入口，要替换执行行为（测试替身）就覆写这一个；单参数版本是 final，
     * 免得覆写了它、Agent 走带回调的这条路时被悄悄绕过。</p>
     */
    public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations,
                                                  Consumer<ToolExecutionResult> onFinished) {
        if (invocations == null || invocations.isEmpty()) {
            return List.of();
        }
        if (CancellationContext.isCancelled()) {
            return invocations.stream()
                    .map(invocation -> ToolExecutionResult.failed(invocation, "用户取消了此次工具调用"))
                    .toList();
        }
        if (invocations.size() == 1) {
            return List.of(runInvocation(invocations.get(0), onFinished));
        }
        // 两种情况按原顺序逐个执行：浏览器工具共用同一个页面状态；批次里只要有写文件调用，
        // 其他调用就可能读到写之前的内容——两个 edit_file 改同一文件时都基于旧内容、后写的覆盖先写的，
        // edit_file 和 mvn test 并行时测试跑的是旧代码。按协议这类调用不该同批发出，但模型不总守规矩。
        if (invocations.stream().anyMatch(invocation ->
                TurnToolPolicy.isBrowserToolName(invocation.name())
                        || FILE_WRITE_TOOLS.contains(invocation.name()))) {
            List<ToolExecutionResult> results = new ArrayList<>(invocations.size());
            for (ToolInvocation invocation : invocations) {
                if (CancellationContext.isCancelled()) {
                    results.add(ToolExecutionResult.failed(invocation, "用户取消了此次工具调用"));
                    continue;
                }
                results.add(runInvocation(invocation, onFinished));
            }
            return results;
        }

        int parallelism = Math.min(invocations.size(), MAX_PARALLEL_TOOLS);
        ExecutorService executor = Executors.newFixedThreadPool(parallelism, r -> {
            Thread thread = new Thread(r, "paicli-tool-executor");
            thread.setDaemon(true);
            return thread;
        });

        try {
            List<Callable<ToolExecutionResult>> tasks = invocations.stream()
                    .<Callable<ToolExecutionResult>>map(invocation -> () -> {
                        if (CancellationContext.isCancelled()) {
                            return ToolExecutionResult.failed(invocation, "用户取消了此次工具调用");
                        }
                        return runInvocation(invocation, onFinished);
                    })
                    .toList();

            List<Future<ToolExecutionResult>> futures =
                    executor.invokeAll(tasks, toolBatchTimeoutSeconds, TimeUnit.SECONDS);

            List<ToolExecutionResult> results = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                ToolInvocation invocation = invocations.get(i);
                Future<ToolExecutionResult> future = futures.get(i);
                if (future.isCancelled()) {
                    results.add(ToolExecutionResult.timedOut(invocation, toolBatchTimeoutSeconds));
                    continue;
                }

                try {
                    results.add(future.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    results.add(ToolExecutionResult.failed(invocation, "工具执行被中断"));
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    String message = cause == null || cause.getMessage() == null
                            ? "未知错误"
                            : cause.getMessage();
                    results.add(ToolExecutionResult.failed(invocation, message));
                }
            }
            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return invocations.stream()
                    .map(invocation -> ToolExecutionResult.failed(invocation, "工具批次执行被中断"))
                    .toList();
        } finally {
            executor.shutdownNow();
        }
    }

    private long elapsedMillis(long startedAtNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
    }

    public boolean hasTool(String name) {
        return tools.containsKey(name);
    }

    private static boolean shouldAudit(String name) {
        return AUDIT_TOOLS.contains(name) || (name != null && name.startsWith("mcp__"));
    }

    private static String mcpDescription(McpToolDescriptor descriptor) {
        String base = descriptor.description() == null || descriptor.description().isBlank()
                ? "MCP server 提供的外部工具"
                : descriptor.description();
        return base + " (MCP server: " + descriptor.serverName() + ", tool: " + descriptor.name() + ")";
    }

    private String executeCommand(Map<String, String> args) {
        String command = args.get("command");
        String normalized = command == null ? "" : command.trim();
        if (normalized.isEmpty()) {
            return "执行命令失败: 命令不能为空";
        }
        checkCommandPolicy(normalized);

        // 申请沙箱外执行：只有审批层在用户点了同意之后才放行，没有审批面的入口一律拒绝。
        // 拒绝时不退回沙箱里跑——模型明确说了要越界，悄悄换成沙箱里执行只会让它看不懂结果。
        boolean sandboxed = commandSandbox.active();
        String escalationNote = "";
        if (sandboxed && CommandSandbox.requestsEscalation(args)) {
            if (!SANDBOX_ESCALATION_APPROVED.get()) {
                throw new PolicyException("申请在沙箱外执行需要用户批准，但当前入口没有审批面板（微信 / Runtime API / 无交互运行），"
                        + "没有执行。请改用沙箱内能完成的做法，或者请用户在交互式终端里操作");
            }
            sandboxed = false;
            escalationNote = "\n（已获用户批准，这条命令在沙箱外执行）";
        }

        ExecutorService outputReaderExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "paicli-command-output");
            thread.setDaemon(true);
            return thread;
        });

        Process process = null;
        CommandSandbox.Launch pendingLaunch = null;
        try {
            CommandSandbox.Launch launch = commandSandbox.launch(normalized, Path.of(projectPath), sandboxed);
            pendingLaunch = launch;
            ProcessBuilder pb = new ProcessBuilder(launch.argv());
            pb.directory(new File(projectPath));
            pb.redirectErrorStream(true);
            commandSandbox.prepareEnvironment(pb.environment(), sandboxed);
            process = pb.start();
            // Linux 沙箱的占位要等沙箱里的进程全部退出再交还：正常结束、超时强杀、用户取消都走这里
            process.onExit().whenComplete((exited, error) -> launch.close());
            pendingLaunch = null;

            Process runningProcess = process;
            Future<String> outputFuture = outputReaderExecutor.submit(() -> readProcessOutput(runningProcess));

            boolean finished = process.waitFor(commandTimeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                if (process.waitFor(2, TimeUnit.SECONDS)) {
                    launch.close();
                }
                outputFuture.cancel(true);
                return "命令执行超时（" + commandTimeoutSeconds + "秒），已强制终止";
            }
            // onExit 的回调是异步的；这里同步交还一次，下一条命令开始前占位已经清掉（close 只生效一次）
            launch.close();

            String output = getCommandOutput(outputFuture);
            int exitCode = process.exitValue();
            String result = String.format("命令执行完成 (exit code: %d)\n%s", exitCode, output);
            if (sandboxed && exitCode != 0) {
                String hint = commandSandbox.failureHint(output);
                if (hint != null) {
                    result += hint;
                }
            }
            return result + escalationNote;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return "用户取消了此次工具调用";
        } catch (Exception e) {
            if (process != null) {
                process.destroyForcibly();
            }
            return "执行命令失败: " + e.getMessage();
        } finally {
            if (pendingLaunch != null) {
                // 进程没启动起来：没有 onExit 可等，直接交还
                pendingLaunch.close();
            }
            outputReaderExecutor.shutdownNow();
        }
    }

    private String readProcessOutput(Process process) throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            return keepHeadAndTail(reader, COMMAND_OUTPUT_HEAD_CHARS, COMMAND_OUTPUT_TAIL_CHARS);
        }
    }

    /**
     * 读完全部输出，超出 head + tail 时只保留开头 headChars 和结尾 tailChars，中间换成省略说明。
     *
     * <p>超出部分也要读到 EOF：不读的话子进程写满管道就会卡住，一直等到命令超时。
     * 结尾用滚动缓冲，内存只和 tailChars 有关，和输出总长无关。</p>
     *
     * <p>两头都尽量切在换行处，避免半行；单行超长（没有换行）时按字符硬切。</p>
     */
    static String keepHeadAndTail(BufferedReader reader, int headChars, int tailChars) throws IOException {
        StringBuilder head = new StringBuilder();
        StringBuilder tail = new StringBuilder();
        long totalChars = 0;
        String line;
        while ((line = reader.readLine()) != null) {
            String chunk = line + "\n";
            totalChars += chunk.length();
            int room = headChars - head.length();
            if (room > 0) {
                if (chunk.length() <= room) {
                    head.append(chunk);
                    continue;
                }
                head.append(chunk, 0, room);
                chunk = chunk.substring(room);
            }
            tail.append(chunk);
            if (tail.length() > tailChars * 2) {
                tail.delete(0, tail.length() - tailChars);
            }
        }
        if (totalChars <= (long) headChars + tailChars) {
            return head.append(tail).toString();
        }

        String headText = head.toString();
        int lastHeadNewline = headText.lastIndexOf('\n');
        if (lastHeadNewline >= 0) {
            headText = headText.substring(0, lastHeadNewline + 1);
        }
        String tailText = tail.length() > tailChars ? tail.substring(tail.length() - tailChars) : tail.toString();
        int firstTailNewline = tailText.indexOf('\n');
        if (firstTailNewline >= 0 && firstTailNewline < tailText.length() - 1) {
            tailText = tailText.substring(firstTailNewline + 1);
        }
        long omitted = totalChars - headText.length() - tailText.length();
        return headText
                + "\n...(中间省略 " + omitted + " 字符，完整输出共 " + totalChars
                + " 字符。需要中间部分时，用 grep / sed 等缩小范围后重新执行)...\n\n"
                + tailText;
    }

    private String getCommandOutput(Future<String> outputFuture) throws Exception {
        try {
            return outputFuture.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            outputFuture.cancel(true);
            return "(命令已结束，但输出读取超时)";
        }
    }

    // 记录定义
    private record Param(String name, String type, String description, boolean required) {}

    public record Tool(String name, String description, JsonNode parameters, ToolExecutor executor) {}

    private record McpRegisteredTool(McpToolDescriptor descriptor, Function<String, ToolOutput> invoker) {}

    public record ToolInvocation(String id, String name, String argumentsJson) {}

    /**
     * @param hookNote PreToolUse / PostToolUse hook 给模型的补充，已套好说明。和 {@code result} 分开放：
     *                 Agent 把它拼在 {@code <untrusted_content>} 包裹之外——这是用户自己脚本的输出，
     *                 拼进工具结果里会被当成外部内容忽略。
     */
    public record ToolExecutionResult(String id, String name, String argumentsJson,
                                      String result, long elapsedMillis, boolean timedOut,
                                      List<com.paicli.llm.LlmClient.ContentPart> imageParts,
                                      boolean successful,
                                      List<String> discoveredUrls,
                                      String hookNote) {
        public ToolExecutionResult {
            imageParts = imageParts == null ? List.of() : List.copyOf(imageParts);
            discoveredUrls = discoveredUrls == null ? List.of() : List.copyOf(discoveredUrls);
            successful = successful && !timedOut;
            hookNote = hookNote == null ? "" : hookNote;
        }

        public ToolExecutionResult(String id, String name, String argumentsJson,
                                   String result, long elapsedMillis, boolean timedOut,
                                   List<com.paicli.llm.LlmClient.ContentPart> imageParts,
                                   boolean successful,
                                   List<String> discoveredUrls) {
            this(id, name, argumentsJson, result, elapsedMillis, timedOut, imageParts, successful,
                    discoveredUrls, "");
        }

        public ToolExecutionResult withHookNote(String note) {
            if (note == null || note.isBlank()) {
                return this;
            }
            return new ToolExecutionResult(id, name, argumentsJson, result, elapsedMillis, timedOut,
                    imageParts, successful, discoveredUrls, note);
        }

        public boolean hasHookNote() {
            return !hookNote.isBlank();
        }

        /** 写进对话历史的工具消息正文：外部内容照常包进 untrusted 标签，hook 的补充拼在标签外面。 */
        public String historyContent() {
            String content = UntrustedContent.forHistory(name, result);
            return hasHookNote() ? content + "\n\n" + hookNote : content;
        }

        /** Backward-compatible constructor for existing registries and tests. */
        public ToolExecutionResult(String id, String name, String argumentsJson,
                                   String result, long elapsedMillis, boolean timedOut,
                                   List<com.paicli.llm.LlmClient.ContentPart> imageParts) {
            this(id, name, argumentsJson, result, elapsedMillis, timedOut, imageParts,
                    !timedOut && !looksLikeFailureText(result), List.of());
        }

        private static ToolExecutionResult completed(ToolInvocation invocation, ToolOutput output, long elapsedMillis) {
            return new ToolExecutionResult(
                    invocation.id(),
                    invocation.name(),
                    invocation.argumentsJson(),
                    output == null ? "" : output.text(),
                    elapsedMillis,
                    false,
                    output == null ? List.of() : output.imageParts(),
                    output != null && output.successful(),
                    output == null ? List.of() : output.discoveredUrls());
        }

        private static ToolExecutionResult completed(ToolInvocation invocation, String result, long elapsedMillis) {
            return completed(invocation, classifyTextOutput(result), elapsedMillis);
        }

        private static ToolExecutionResult failed(ToolInvocation invocation, String message) {
            return completed(invocation, "工具执行失败: " + message, 0);
        }

        private static ToolExecutionResult timedOut(ToolInvocation invocation, long timeoutSeconds) {
            return new ToolExecutionResult(
                    invocation.id(),
                    invocation.name(),
                    invocation.argumentsJson(),
                    "工具执行超时（" + timeoutSeconds + "秒），已取消",
                    timeoutSeconds * 1000,
                    true,
                    List.of(),
                    false,
                    List.of()
            );
        }

        public boolean hasImageParts() {
            return imageParts != null && !imageParts.isEmpty();
        }
    }

    public interface ToolExecutor {
        String execute(Map<String, String> args);
    }
}

package com.paicli.hook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 执行 hook：按事件和 matcher 挑出要跑的命令，用 {@code bash -c} 依次执行，stdin 交给它一段 JSON，
 * 再按退出码和 stdout 决定拦不拦、注入什么。约定和 Claude Code 一致：
 * <ul>
 *   <li>退出码 0：成功。stdout 是 JSON 时读 {@code decision} / {@code reason} /
 *       {@code hookSpecificOutput.permissionDecision} / {@code additionalContext} / {@code systemMessage}；
 *       是纯文本时只有 SessionStart 和 UserPromptSubmit 把它当上下文。</li>
 *   <li>退出码 2：拦截，stderr 是原因。</li>
 *   <li>其他退出码、超时、起不来：不拦截，给用户一行警告，流程照常。</li>
 * </ul>
 *
 * <p><b>hook 只能收紧，不能放宽。</b>PreToolUse 返回的 {@code allow} / {@code ask} 一律忽略：
 * 审批、PathGuard、CommandGuard、命令沙箱都是安全边界，用户配置的脚本也不该替用户点「同意」。</p>
 *
 * <p>hook 命令不进命令沙箱：它是用户自己配置的程序，和 Claude Code、git hooks 一样以用户身份运行。
 * 也正因为这样，模型不能写项目里的 hooks.json（见 ToolRegistry），配置只在启动时读一次。</p>
 *
 * <p>线程安全：并行的工具调用会同时触发 PreToolUse / PostToolUse，这里除了几个 volatile 字段没有可变状态。</p>
 */
public class HookRunner {

    private static final Logger log = LoggerFactory.getLogger(HookRunner.class);

    /** 设成 off（或 false / 0）时整体关闭 hook，配置照常加载，/hooks 里能看到但一条都不执行。 */
    public static final String SWITCH_PROPERTY = "paicli.hooks";
    /** Stop / SubagentStop 每次 run 最多能让模型继续几次。 */
    public static final String STOP_MAX_PROPERTY = "paicli.hooks.stop.max";
    public static final int DEFAULT_STOP_MAX = 3;
    /** 单条 hook 输出注入给模型的上限，和 Claude Code 一样是 10000 字符。 */
    static final int MAX_INJECTED_CHARS = 10_000;
    /** 读进内存的输出上限；超出部分照样读到 EOF（不读的话写满管道的进程会卡住），只是丢掉。 */
    private static final int MAX_CAPTURED_CHARS = 100_000;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 写 stdin、读 stdout / stderr 用的线程。守护线程：hook 卡住时不能拖住 JVM 退出。 */
    private static final ExecutorService IO = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "paicli-hook-io");
        thread.setDaemon(true);
        return thread;
    });

    private final HookConfig config;
    private final Path projectDir;
    private volatile Consumer<String> notifier = message -> log.info("[hook] {}", message);
    private volatile String sessionId = "";
    private volatile String transcriptPath;

    public HookRunner(HookConfig config, Path projectDir) {
        this.config = config == null ? HookConfig.empty() : config;
        this.projectDir = (projectDir == null ? Path.of(".") : projectDir).toAbsolutePath().normalize();
    }

    /** 什么都不做的默认值。裸 {@code new ToolRegistry()}（测试里最常见）用它，行为和没有 hook 时完全一样。 */
    public static HookRunner disabled() {
        return new HookRunner(HookConfig.empty(), Path.of("."));
    }

    /** 读取用户级和项目级配置。三个入口（交互式、serve、微信）都用它，免得某个入口漏掉。 */
    public static HookRunner load(Path home, Path projectDir) {
        return new HookRunner(HookConfigLoader.forProject(home, projectDir).load(), projectDir);
    }

    public HookConfig config() {
        return config;
    }

    public Path projectDir() {
        return projectDir;
    }

    /** 有配置且没被 {@code -Dpaicli.hooks=off} 关掉。每次都读系统属性，测试和排查时可以随时开关。 */
    public boolean active() {
        return !config.isEmpty() && !switchedOff();
    }

    public static boolean switchedOff() {
        String value = System.getProperty(SWITCH_PROPERTY);
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase();
        return normalized.equals("off") || normalized.equals("false") || normalized.equals("0");
    }

    public static int stopContinuationLimit() {
        String value = System.getProperty(STOP_MAX_PROPERTY);
        if (value == null || value.isBlank()) {
            return DEFAULT_STOP_MAX;
        }
        try {
            return Math.max(0, Integer.parseInt(value.trim()));
        } catch (NumberFormatException e) {
            return DEFAULT_STOP_MAX;
        }
    }

    /** 给用户看的提示（警告、systemMessage、拦截说明）往哪儿写。交互式接 Renderer，其余入口写日志。 */
    public void setNotifier(Consumer<String> notifier) {
        this.notifier = notifier == null ? message -> log.info("[hook] {}", message) : notifier;
    }

    public void notifyUser(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        try {
            notifier.accept(message);
        } catch (RuntimeException e) {
            log.warn("hook 提示输出失败: {}", message, e);
        }
    }

    /** stdin 里的 {@code session_id} / {@code transcript_path}：会话账本的编号和文件。 */
    public void bindSession(String sessionId, Path transcriptPath) {
        this.sessionId = sessionId == null ? "" : sessionId;
        this.transcriptPath = transcriptPath == null ? null : transcriptPath.toAbsolutePath().toString();
    }

    /** 启动画面上的一行说明；没有配置也没有警告时为空串。 */
    public String startupSummary() {
        StringBuilder summary = new StringBuilder();
        if (!config.isEmpty()) {
            summary.append("已加载 ").append(config.definitions().size()).append(" 个 hook（用户级 ")
                    .append(config.count(HookDefinition.Scope.USER)).append(" / 项目级 ")
                    .append(config.count(HookDefinition.Scope.PROJECT)).append("），/hooks 查看");
            if (switchedOff()) {
                summary.append("；已被 -D").append(SWITCH_PROPERTY).append("=off 关闭");
            }
        }
        for (String warning : config.warnings()) {
            if (!summary.isEmpty()) {
                summary.append('\n');
            }
            summary.append("hook 配置：").append(warning);
        }
        return summary.toString();
    }

    // ---------------------------------------------------------------- 事件入口

    public HookResult sessionStart(String source) {
        return run(HookEvent.SESSION_START, source, payload -> payload.put("source", nullToEmpty(source)));
    }

    public HookResult userPromptSubmit(String prompt) {
        return run(HookEvent.USER_PROMPT_SUBMIT, null, payload -> payload.put("prompt", nullToEmpty(prompt)));
    }

    public HookResult preToolUse(String toolName, String toolUseId, String argumentsJson) {
        return run(HookEvent.PRE_TOOL_USE, toolName, payload -> {
            payload.put("tool_name", nullToEmpty(toolName));
            payload.set("tool_input", toolInput(argumentsJson));
            payload.put("tool_use_id", nullToEmpty(toolUseId));
        });
    }

    public HookResult postToolUse(String toolName, String toolUseId, String argumentsJson,
                                  String output, boolean success) {
        return run(HookEvent.POST_TOOL_USE, toolName, payload -> {
            payload.put("tool_name", nullToEmpty(toolName));
            payload.set("tool_input", toolInput(argumentsJson));
            payload.put("tool_use_id", nullToEmpty(toolUseId));
            ObjectNode response = payload.putObject("tool_response");
            response.put("output", nullToEmpty(output));
            response.put("success", success);
        });
    }

    /**
     * @param subagent       true 时触发 SubagentStop，否则 Stop
     * @param stopHookActive 这次 run 是否已经因为 Stop hook 继续过；脚本据此避免无限要求继续
     */
    public HookResult stop(boolean subagent, boolean stopHookActive, String lastAssistantMessage) {
        return run(subagent ? HookEvent.SUBAGENT_STOP : HookEvent.STOP, null, payload -> {
            payload.put("stop_hook_active", stopHookActive);
            payload.put("last_assistant_message", nullToEmpty(lastAssistantMessage));
        });
    }

    // ---------------------------------------------------------------- 执行

    private HookResult run(HookEvent event, String matchTarget, Consumer<ObjectNode> extras) {
        if (!active()) {
            return HookResult.NONE;
        }
        List<HookDefinition> matching = config.forEvent(event).stream()
                .filter(definition -> definition.matches(matchTarget))
                .toList();
        if (matching.isEmpty()) {
            return HookResult.NONE;
        }
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("session_id", sessionId);
        if (transcriptPath == null) {
            payload.putNull("transcript_path");
        } else {
            payload.put("transcript_path", transcriptPath);
        }
        payload.put("cwd", projectDir.toString());
        payload.put("hook_event_name", event.configName());
        extras.accept(payload);
        String stdin = payload.toString();

        StringBuilder context = new StringBuilder();
        for (HookDefinition definition : matching) {
            Outcome outcome = interpret(event, definition, execute(definition, stdin));
            if (!outcome.context().isEmpty()) {
                if (!context.isEmpty()) {
                    context.append("\n\n");
                }
                context.append(outcome.context());
            }
            if (outcome.blocked()) {
                // 第一条拦下的就够了：工具已经不会执行，后面的 hook 没有要拦的东西
                return new HookResult(true, outcome.reason(), context.toString());
            }
        }
        return new HookResult(false, "", context.toString());
    }

    private Outcome interpret(HookEvent event, HookDefinition definition, Execution execution) {
        String label = event.configName() + " hook「" + abbreviate(definition.command(), 60) + "」";
        if (execution.startError() != null) {
            notifyUser("⚠️ " + label + " 没能启动：" + execution.startError());
            return Outcome.NONE;
        }
        if (execution.interrupted()) {
            return Outcome.NONE;
        }
        if (execution.timedOut()) {
            notifyUser("⚠️ " + label + " 超过 " + definition.timeoutSeconds() + " 秒没结束，已终止");
            return Outcome.NONE;
        }
        if (execution.exitCode() == 2) {
            String reason = firstNonBlank(execution.stderr(), execution.stdout(), "hook 没有给出原因");
            if (event.canBlock()) {
                return new Outcome(true, cap(reason), "");
            }
            notifyUser("⚠️ " + label + " 退出码 2，但这个事件不能拦截：" + firstLine(reason));
            return Outcome.NONE;
        }
        if (execution.exitCode() != 0) {
            String stderr = execution.stderr().strip();
            notifyUser("⚠️ " + label + " 执行失败（退出码 " + execution.exitCode() + "）"
                    + (stderr.isEmpty() ? "" : "：" + firstLine(stderr)));
            return Outcome.NONE;
        }

        String stdout = execution.stdout().strip();
        JsonNode json = parseJsonObject(stdout);
        if (json == null) {
            return event.plainStdoutIsContext() && !stdout.isEmpty()
                    ? new Outcome(false, "", cap(stdout))
                    : Outcome.NONE;
        }
        String systemMessage = json.path("systemMessage").asText("");
        if (!systemMessage.isBlank()) {
            notifyUser("🪝 " + systemMessage.strip());
        }
        JsonNode specific = json.path("hookSpecificOutput");
        String additionalContext = firstNonBlank(
                specific.path("additionalContext").asText(""),
                json.path("additionalContext").asText(""),
                "");
        boolean denied = "deny".equalsIgnoreCase(specific.path("permissionDecision").asText(""));
        boolean blocked = "block".equalsIgnoreCase(json.path("decision").asText(""));
        if ((denied || blocked) && event.canBlock()) {
            String reason = denied
                    ? firstNonBlank(specific.path("permissionDecisionReason").asText(""),
                    json.path("reason").asText(""), "hook 没有给出原因")
                    : firstNonBlank(json.path("reason").asText(""), "hook 没有给出原因", "");
            return new Outcome(true, cap(reason), cap(additionalContext));
        }
        return new Outcome(false, "", cap(additionalContext));
    }

    private Execution execute(HookDefinition definition, String stdin) {
        long started = System.nanoTime();
        ProcessBuilder builder = new ProcessBuilder("bash", "-c", definition.command());
        builder.directory(projectDir.toFile());
        builder.environment().put("PAICLI_PROJECT_DIR", projectDir.toString());
        // 现成的 Claude Code hook 脚本多半用这个变量找项目根
        builder.environment().put("CLAUDE_PROJECT_DIR", projectDir.toString());
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            log.warn("hook 启动失败: event={}, command={}", definition.event().configName(), definition.command(), e);
            return Execution.startFailed(e.getMessage());
        }
        // stdin 单独写：write_file 的参数可能有几 MB，不读 stdin 的脚本会让同步写入卡在管道上
        Future<?> writer = IO.submit(() -> {
            try (OutputStream in = process.getOutputStream()) {
                in.write(stdin.getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // 脚本没读 stdin 就退出了，管道断开属于正常情况
            }
        });
        Future<String> stdout = IO.submit(() -> readCapped(process.getInputStream()));
        Future<String> stderr = IO.submit(() -> readCapped(process.getErrorStream()));
        try {
            if (!process.waitFor(definition.timeoutSeconds(), TimeUnit.SECONDS)) {
                destroyTree(process);
                log.warn("hook 超时: event={}, timeout={}s, command={}",
                        definition.event().configName(), definition.timeoutSeconds(), definition.command());
                return Execution.TIMED_OUT;
            }
            Execution execution = new Execution(process.exitValue(), await(stdout), await(stderr),
                    false, false, null);
            log.info("hook 完成: event={}, exit={}, elapsedMs={}, command={}",
                    definition.event().configName(), execution.exitCode(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), abbreviate(definition.command(), 120));
            return execution;
        } catch (InterruptedException e) {
            // 用户按 ESC 取消时工作线程会被中断：hook 跟着结束，不留在后台
            destroyTree(process);
            Thread.currentThread().interrupt();
            return Execution.INTERRUPTED;
        } finally {
            writer.cancel(true);
        }
    }

    /** bash -c 起的子进程（比如 sleep）还握着输出管道，只杀 bash 的话读线程会一直等下去。 */
    private static void destroyTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private static String readCapped(InputStream stream) throws IOException {
        StringBuilder kept = new StringBuilder();
        char[] buffer = new char[8192];
        try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            int read;
            while ((read = reader.read(buffer)) != -1) {
                int room = MAX_CAPTURED_CHARS - kept.length();
                if (room > 0) {
                    kept.append(buffer, 0, Math.min(room, read));
                }
            }
        }
        return kept.toString();
    }

    private static String await(Future<String> future) {
        try {
            return Objects.requireNonNullElse(future.get(2, TimeUnit.SECONDS), "");
        } catch (Exception e) {
            future.cancel(true);
            return "";
        }
    }

    // ---------------------------------------------------------------- 小工具

    private static JsonNode toolInput(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(argumentsJson);
            return parsed == null ? MAPPER.createObjectNode() : parsed;
        } catch (IOException e) {
            return TextNode.valueOf(argumentsJson);
        }
    }

    private static JsonNode parseJsonObject(String text) {
        if (!text.startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(text);
            return node != null && node.isObject() ? node : null;
        } catch (IOException e) {
            return null;
        }
    }

    static String cap(String text) {
        String value = text == null ? "" : text.strip();
        if (value.length() <= MAX_INJECTED_CHARS) {
            return value;
        }
        return value.substring(0, MAX_INJECTED_CHARS)
                + "\n...(hook 输出超过 " + MAX_INJECTED_CHARS + " 字符，已截断，原长度 " + value.length() + ")";
    }

    static String firstLine(String text) {
        String value = text == null ? "" : text.strip();
        int newline = value.indexOf('\n');
        return abbreviate(newline < 0 ? value : value.substring(0, newline), 200);
    }

    private static String abbreviate(String text, int max) {
        String value = text == null ? "" : text.strip().replaceAll("\\s+", " ");
        return value.length() <= max ? value : value.substring(0, max - 1) + "…";
    }

    private static String firstNonBlank(String first, String second, String fallback) {
        if (first != null && !first.isBlank()) {
            return first.strip();
        }
        if (second != null && !second.isBlank()) {
            return second.strip();
        }
        return fallback;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private record Outcome(boolean blocked, String reason, String context) {
        static final Outcome NONE = new Outcome(false, "", "");
    }

    private record Execution(int exitCode, String stdout, String stderr,
                             boolean timedOut, boolean interrupted, String startError) {
        static final Execution TIMED_OUT = new Execution(-1, "", "", true, false, null);
        static final Execution INTERRUPTED = new Execution(-1, "", "", false, true, null);

        static Execution startFailed(String message) {
            return new Execution(-1, "", "", false, false, message == null ? "未知错误" : message);
        }
    }
}

package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.render.Renderer;
import com.paicli.tool.ModelContext;
import com.paicli.tool.SubAgentSpawner;
import com.paicli.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * {@code spawn_agent} 的实现：派一个只读子 Agent 去查一件事，只把结论摘要交回来。
 *
 * <p>价值不在"多一个 Agent"，在**上下文隔离**：宽范围探索会产生大量文件全文和搜索命中行，
 * 这些内容对主 Agent 只是找答案的过程，不是答案本身。让它们留在子 Agent 里用完即弃，
 * 主 Agent 只拿回几百字摘要。</p>
 *
 * <p>三道约束：</p>
 * <ul>
 *   <li>工具白名单只有四个只读工具，且不含 {@code spawn_agent}——递归防护靠这个，不靠深度计数</li>
 *   <li>显式硬轮数上限，防止探索无限发散</li>
 *   <li>执行期间 {@link ModelContext#bind} 自己的 provider/model，避免污染共享 ToolRegistry 上的字段</li>
 * </ul>
 *
 * <p>子 Agent 与主 Agent 共享同一个 ToolRegistry，所以 PathGuard、审计日志这些防线照常生效。</p>
 */
public final class ReadOnlyExplorer implements SubAgentSpawner {

    private static final Logger log = LoggerFactory.getLogger(ReadOnlyExplorer.class);

    /** 只读工具集。刻意不含 spawn_agent，也不含任何写入、执行、联网工具。 */
    public static final Set<String> READ_ONLY_TOOLS =
            Set.of("read_file", "list_dir", "glob_files", "grep_code");

    /** 探索最多转多少轮。展开到十几轮还没收敛，说明任务本身该拆了。 */
    static final int MAX_ITERATIONS = 12;

    private static final int STAGNATION_WINDOW = 3;

    /**
     * 默认输出目标：空流。
     *
     * <p>子 Agent 的中间过程不回流到主 Agent 的 conversationHistory——这一点永远成立，
     * 它的交付物只有返回的摘要。但「不进模型上下文」和「不给人看」是两件事：
     * 交互式启动路径会通过 {@link #setOutputSupplier} 换成 {@code Renderer.stream()}，
     * 让用户能看见它转了几轮、调了哪些工具。</p>
     *
     * <p>非交互入口（微信通道 / Runtime API / headless / 测试）保持空流：
     * 那些地方要么没有终端，要么输出会污染协议流。</p>
     */
    private static final PrintStream SILENT = new PrintStream(OutputStream.nullOutputStream(),
            true, StandardCharsets.UTF_8);

    private final Supplier<LlmClient> llmClientSupplier;
    private final ToolRegistry toolRegistry;
    private final AtomicLong sequence = new AtomicLong();

    /**
     * 每次派生时重新取流，而不是构造期捕获一个 PrintStream——理由和
     * {@link #llmClientSupplier} 相同：renderer 的生命周期不由本类掌握，
     * 捕获实例会在 renderer 被替换后写进一个已经没人读的流里。
     */
    private volatile Supplier<PrintStream> outputSupplier = () -> SILENT;
    private volatile Renderer renderer;

    /**
     * 取 LlmClient 用 Supplier 而不是直接持有实例：用户可以用 {@code /model} 在会话中途换模型，
     * 捕获初始客户端会让子 Agent 一直跑在旧模型上。
     */
    public ReadOnlyExplorer(Supplier<LlmClient> llmClientSupplier, ToolRegistry toolRegistry) {
        this.llmClientSupplier = llmClientSupplier;
        this.toolRegistry = toolRegistry;
    }

    public ReadOnlyExplorer(LlmClient llmClient, ToolRegistry toolRegistry) {
        this(() -> llmClient, toolRegistry);
    }

    /**
     * 把子 Agent 的执行过程写到指定流。交互式启动路径传 {@code renderer::stream}，
     * 不调用则保持 {@link #SILENT}。
     *
     * <p>传 null 会恢复默认的空流，便于调用方在关闭 renderer 时摘掉引用。</p>
     */
    public void setOutputSupplier(Supplier<PrintStream> outputSupplier) {
        this.outputSupplier = outputSupplier == null ? () -> SILENT : outputSupplier;
    }

    /**
     * 绑定交互式渲染器：探索期间在工具等待区实时刷新进度，结束后自动收起成一行可展开的折叠块，
     * 避免把多轮探索思考与中间输出整屏铺到主对话流。
     */
    public void setRenderer(Renderer renderer) {
        this.renderer = renderer;
    }

    @Override
    public String explore(String task) {
        String name = "explorer-" + sequence.incrementAndGet();
        LlmClient llmClient = llmClientSupplier.get();
        if (llmClient == null) {
            return "子 Agent 探索失败: 当前没有可用的 LLM 客户端";
        }
        log.info("[{}] spawned for read-only exploration", name);

        SubAgent explorer = new SubAgent(name, AgentRole.EXPLORER, llmClient, toolRegistry);
        explorer.setAllowedTools(READ_ONLY_TOOLS);
        explorer.setBudgetSupplier(() ->
                new AgentBudget(Integer.MAX_VALUE, STAGNATION_WINDOW, MAX_ITERATIONS));
        // 不显式设 TurnToolPolicy：SubAgent 会走 forExplicitTask(task) 这条为派发任务准备的路径。
        // 网络权限这里不构成风险——白名单里本来就没有联网工具。

        try (ModelContext.Scope ignored =
                     ModelContext.bind(llmClient.getProviderName(), llmClient.getModelName())) {
            Renderer activeRenderer = this.renderer;
            if (activeRenderer != null && activeRenderer.supportsActivityPanel()) {
                return exploreCollapsed(name, task, explorer, activeRenderer);
            }
            PrintStream out = outputSupplier.get();
            AgentMessage result = explorer.execute(
                    AgentMessage.task("main", task), out == null ? SILENT : out);
            if (result.type() == AgentMessage.Type.ERROR) {
                log.warn("[{}] exploration failed: {}", name, result.content());
                return "子 Agent 探索失败: " + result.content();
            }
            log.info("[{}] exploration finished, summary length={}", name,
                    result.content() == null ? 0 : result.content().length());
            return result.content();
        }
    }

    private String exploreCollapsed(String name, String task, SubAgent explorer, Renderer activeRenderer) {
        ByteArrayOutputStream rawBuffer = new ByteArrayOutputStream();
        StringBuilder currentLine = new StringBuilder();
        List<String> toolStepSummaries = new ArrayList<>();
        PrintStream capturingOut = new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                if (len <= 0) {
                    return;
                }
                rawBuffer.write(b, off, len);
                String chunk = new String(b, off, len, StandardCharsets.UTF_8);
                synchronized (currentLine) {
                    for (int i = 0; i < chunk.length(); i++) {
                        char ch = chunk.charAt(i);
                        if (ch == '\n') {
                            String plain = stripAnsiSimple(currentLine.toString()).trim();
                            currentLine.setLength(0);
                            if (plain.startsWith("📖") || plain.startsWith("📂")
                                    || plain.startsWith("🔍") || plain.startsWith("🔎")
                                    || plain.startsWith("🔧")) {
                                toolStepSummaries.add(plain);
                                activeRenderer.updateToolWait("Running spawn_agent · [" + name + "] " + plain);
                            }
                        } else if (ch != '\r') {
                            currentLine.append(ch);
                        }
                    }
                }
            }
        }, true, StandardCharsets.UTF_8);

        AgentMessage result = explorer.execute(AgentMessage.task("main", task), capturingOut);
        List<String> detailLines = Arrays.stream(rawBuffer.toString(StandardCharsets.UTF_8).split("\\R"))
                .filter(line -> !line.isBlank())
                .toList();
        String compactTask = task == null ? "" : task.replaceAll("\\s+", " ").trim();
        if (compactTask.length() > 42) {
            compactTask = compactTask.substring(0, 39) + "...";
        }
        String stepHint = toolStepSummaries.isEmpty() ? "探索完成" : "共 " + toolStepSummaries.size() + " 步只读探查";
        activeRenderer.appendCollapsedBlock(
                "🕵️ [" + name + "] " + stepHint + (compactTask.isEmpty() ? "" : " · " + compactTask),
                detailLines);

        if (result.type() == AgentMessage.Type.ERROR) {
            log.warn("[{}] exploration failed: {}", name, result.content());
            return "子 Agent 探索失败: " + result.content();
        }
        log.info("[{}] exploration finished, summary length={}", name,
                result.content() == null ? 0 : result.content().length());
        return result.content();
    }

    private static String stripAnsiSimple(String text) {
        return text == null ? "" : text.replaceAll("\u001B\\[[;\\d]*[ -/]*[@-~]", "");
    }

    /** 供测试与文档引用：这个子 Agent 实际能用的工具。 */
    public static List<String> readOnlyToolNames() {
        return READ_ONLY_TOOLS.stream().sorted().toList();
    }
}

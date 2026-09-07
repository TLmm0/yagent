package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.tool.ModelContext;
import com.paicli.tool.SubAgentSpawner;
import com.paicli.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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

    /** 子 Agent 的输出不进主 transcript，丢到空流里；它的交付物只有返回的摘要。 */
    private static final PrintStream SILENT = new PrintStream(OutputStream.nullOutputStream(),
            true, StandardCharsets.UTF_8);

    private final Supplier<LlmClient> llmClientSupplier;
    private final ToolRegistry toolRegistry;
    private final AtomicLong sequence = new AtomicLong();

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
            AgentMessage result = explorer.execute(AgentMessage.task("main", task), SILENT);
            if (result.type() == AgentMessage.Type.ERROR) {
                log.warn("[{}] exploration failed: {}", name, result.content());
                return "子 Agent 探索失败: " + result.content();
            }
            log.info("[{}] exploration finished, summary length={}", name,
                    result.content() == null ? 0 : result.content().length());
            return result.content();
        }
    }

    /** 供测试与文档引用：这个子 Agent 实际能用的工具。 */
    public static List<String> readOnlyToolNames() {
        return READ_ONLY_TOOLS.stream().sorted().toList();
    }
}

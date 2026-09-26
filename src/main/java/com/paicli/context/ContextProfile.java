package com.paicli.context;

import com.paicli.llm.LlmClient;

/**
 * 上下文策略配置。
 *
 * **设计原则**：没有"长 / 短 / 平衡"模式分档。所有参数都是 maxContextWindow 的简单函数，
 * 全模型走同一套行为，只是 window 大小不同导致触发时机和容量不同。
 *
 * 全局常量：
 * - 压缩触发阈值：预留最多 20k token 摘要输出空间，小窗口按 window/4 缩小预留
 *
 * 按 window 派生：
 * - 短期记忆预算 = window × 0.45
 * - 注入到 system prompt 的相关记忆 token 上限 = window × 0.005，封顶 5000
 * - MCP resource 索引注入：window ≥ 32k 才有意义（再小就挤）
 */
public record ContextProfile(
        int maxContextWindow,
        int agentTokenBudget,
        double compressionTriggerRatio,
        int shortTermMemoryBudget,
        int memoryContextTokens,
        boolean mcpResourceIndexEnabled,
        boolean promptCachingSupported,
        String promptCacheMode
) {
    /**
     * 自动压缩触发线从 window 里扣掉的输出预留（小窗口按 window/4 等比缩小，不会把 trigger 压到负数）。
     *
     * 名字说的是「摘要输出」，但摘要那次调用其实是**独立请求**：
     * {@code ConversationHistoryCompactor.summarize()} 自己组 [system, user] 两条消息，输入被
     * {@code MAX_SUMMARY_INPUT_CHARS}(60k 字符 ≈ 15k token) 截断，离窗口远得很，不需要主历史替它留空间。
     *
     * 这个预留真正守的是**主请求自己发得出去**。压缩检查在发送前做，检查通过就意味着占用可以合法地
     * 贴到 trigger，所以 {@code window - trigger} 必须同时装下：
     * 1. 这一轮生成的输出；
     * 2. {@code TokenBudget.estimateMessagesTokens()} 没算进去的工具 schema —— 它只量消息，不量 tools 数组，
     *    而 {@code Agent.estimateCurrentContextTokens()}（状态栏 ctx）是算的，两边口径不一致，
     *    真实 input 一直比触发判断看到的大一截。
     *
     * 注意 Anthropic 路径有硬约束：请求必带 max_tokens（{@code AnthropicClient.DEFAULT_MAX_TOKENS} = 32k），
     * API 规则是 input + max_tokens ≤ window，不满足在生成前直接 400，不是截断。
     * 200k 窗口下 trigger = 180k，而 input 超过 168k 就已经越界，等于留了一段 12k 宽的硬失败区间。
     * OpenAI-compatible 客户端（glm / deepseek / kimi / step / xfyun）压根不发 max_tokens，没有这条前置校验。
     * 所以这个常量迟早要下放给各 LlmClient 自己声明输出预留，而不是全 provider 共用一个数。
     */
    public static final int MAX_SUMMARY_OUTPUT_RESERVE_TOKENS = 20_000;

    /**
     * {@code compressionTriggerRatio()} 的下限，**只影响显示**。
     *
     * 真正的压缩闸门是绝对值 {@code compressionTriggerTokens()}；ratio 只喂给
     * {@code summary()} 和 {@code Agent} 的配置打印（"压缩阈值: N%"）。所以这个下限的作用仅仅是
     * 防止极小 window 算出「阈值 12%」这种吓人的数字，改它不会改变任何压缩行为。
     */
    public static final double MIN_COMPRESSION_TRIGGER_RATIO = 0.50;

    /**
     * window 的下限。挡的是 client 报了 0 / 负数 / 异常小的窗口——那些值会让按比例派生的预算
     * （agentBudget、shortTermBudget、memoryContextTokens）一起塌成 0，后面每个 Math.max 都得单独兜底。
     * 在入口统一抬到 8k，后面的派生函数就可以假定 window 是个正常数。
     * 注意它和 {@code from()} 里 {@code llmClient == null} 时的 128k 默认值是两回事：
     * 那个是「完全不知道」的兜底，这个是「知道但不可信」的地板。
     */
    private static final int MIN_WINDOW = 8_000;

    /**
     * 低于这个 window 就不往 system prompt 里注入 MCP resource 索引。
     * 索引是「可能用得上」的候选清单，不是当前任务必需的内容；window 小的时候它会把
     * 真正要读的文件和工具结果挤出去，净效果是负的。32k 是拍的，判据是「索引 + 基础 prompt
     * 占掉后还剩得下几轮工具往返」。
     */
    private static final int MCP_RESOURCE_INDEX_MIN_WINDOW = 32_000;

    public static ContextProfile from(LlmClient llmClient) {
        int window = Math.max(MIN_WINDOW, llmClient == null ? 128_000 : llmClient.maxContextWindow());
        return new ContextProfile(
                window,
                agentBudget(window),
                compressionTriggerRatio(window),
                shortTermBudget(window),
                memoryContextTokens(window),
                window >= MCP_RESOURCE_INDEX_MIN_WINDOW,
                llmClient != null && llmClient.supportsPromptCaching(),
                llmClient == null ? "none" : llmClient.promptCacheMode()
        );
    }

    public static ContextProfile custom(int contextWindow, int shortTermMemoryBudget) {
        int window = Math.max(MIN_WINDOW, contextWindow);
        int shortTerm = Math.max(1, shortTermMemoryBudget);
        return new ContextProfile(
                window,
                agentBudget(window),
                compressionTriggerRatio(window),
                shortTerm,
                memoryContextTokens(window),
                window >= MCP_RESOURCE_INDEX_MIN_WINDOW,
                false,
                "none"
        );
    }

    /** 触发压缩的绝对 token 阈值（占用 ≥ 此值即压缩） */
    public int compressionTriggerTokens() {
        return autoCompactTriggerTokens(maxContextWindow);
    }

    public String summary() {
        return "window: " + maxContextWindow
                + " | 压缩阈值: " + (int) (compressionTriggerRatio * 100) + "% (" + compressionTriggerTokens() + " tokens)"
                + " | 短期记忆预算: " + shortTermMemoryBudget
                + " | MCP resource 索引: " + (mcpResourceIndexEnabled ? "on" : "off")
                + " | prompt cache: " + promptCacheMode;
    }

    private static int agentBudget(int window) {
        // Agent 单次 run 的 token 上限（input + output 累计），保 20% 余量给响应突发
        return Math.max(4_000, (int) Math.floor(window * 0.8));
    }

    private static int shortTermBudget(int window) {
        return Math.max(4_000, (int) Math.floor(window * 0.45));
    }

    private static int memoryContextTokens(int window) {
        return Math.max(500, Math.min(5_000, window / 200));
    }

    private static double compressionTriggerRatio(int window) {
        return Math.max(MIN_COMPRESSION_TRIGGER_RATIO,
                Math.min(0.99, autoCompactTriggerTokens(window) / (double) window));
    }

    private static int autoCompactTriggerTokens(int window) {
        int safeWindow = Math.max(MIN_WINDOW, window);
        int summaryReserve = Math.min(MAX_SUMMARY_OUTPUT_RESERVE_TOKENS, Math.max(1_000, safeWindow / 4));
        int trigger = safeWindow - summaryReserve;
        return Math.max(1_000, Math.min(safeWindow - 1, trigger));
    }
}

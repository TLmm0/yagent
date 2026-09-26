package com.paicli.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.paicli.llm.LlmClient;
import com.paicli.context.ContextProfile;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Agent 循环的退出预算。
 *
 * 设计目标是把"是否继续下一轮"的主导权交给 LLM 自己——只要它返回 content 不再调用工具，
 * 循环就退出。本类只承担三种"保险阀"职责，避免模型在异常情况下无限重复同一动作：
 *
 * 1. Token 预算：累计 input + output token 超过阈值后强制收尾（**默认无限**，仅显式配置时生效）
 * 2. 停滞检测：最近若干轮工具调用构成重复的循环节，判定为死循环
 * 3. 可选硬轮数兜底：只有显式配置 hardMaxIterations 时才限制迭代轮数
 *
 * 停滞检测识别周期 1..{@link #MAX_STAGNATION_PERIOD} 的循环：周期 1 是「连续 N 轮完全相同」，
 * 周期 2 抓 A→B→A→B 这类交替打转，周期 3 抓三步循环。只比连续相同会漏掉全部交替型循环，
 * 而模型在两个文件、两个假设之间来回摇摆恰恰是最常见的卡法。周期上限取 3 是因为再长的
 * 「循环」多半是正常的多步骤工作流，继续放大会开始误杀。
 *
 * 参数在参与签名前会做 JSON 规范化（递归按键排序 + 重新序列化），否则键顺序或空白的微小差异
 * 会让同一个调用产生两个签名，纯假阴性。
 *
 * 模型不调工具的那一轮不清空窗口，而是记一个哨兵签名——否则「调用 → 解释两句 → 调用」
 * 这种边说边重试的循环永远攒不满窗口。
 *
 * 首次判定停滞时调用方应先通过 {@link #consumeStagnationNudge()} 提醒模型一次而不是直接收尾：
 * 模型陷入循环通常是没意识到自己在重复，一句提醒经常就能跳出来。提醒每次 run 只发一次，
 * 之后再次命中才真正收尾，最坏情况只多跑 stagnationWindow 轮。
 *
 * 这三个条件按"先到先触发"判定，任何一个命中都会让循环结束。
 *
 * 配置读取顺序（以 {@link #fromSystemProperties()} 为准）：
 * 1. 系统属性：{@code paicli.react.token.budget} / {@code paicli.react.stagnation.window} /
 *    {@code paicli.react.hard.max.iterations}
 * 2. 默认值：token 预算 = Integer.MAX_VALUE（实质不限）/ 连续 3 次相同工具调用 / 不限制轮数
 *
 * 设计取舍：长上下文模型（GLM-5.1 200k / DeepSeek V4 1M）配合套餐用户的"无限 token"诉求，
 * 默认不再以 80% × window 为硬限——让 LLM 自然停在它该停的地方。需要严格成本控制的
 * 场景（CI / 自动化批跑）通过 {@code -Dpaicli.react.token.budget=N} 显式启用。
 * 默认死循环防护交给 stagnation 检测；无人值守、CI 或严格成本控制场景可显式配置
 * hardMaxIterations。显式预算命中后，调用方应禁用工具并执行一次最佳努力收尾，
 * 而不是丢弃已经完成的工作。
 */
public class AgentBudget {

    /**
     * {@link #check()} 的判定结果。声明顺序即判定优先级——停滞排在 token 预算之前，
     * 因为「原地打转」比「超预算」更有诊断价值：前者指向具体故障，后者只说明跑得久。
     *
     * <p>注意这四个值都不是循环的**主**退出条件。主退出条件是模型不再返回 tool_calls，
     * 由 LLM 自己决定；这里只是防止异常情况下无限跑下去的保险阀。</p>
     */
    public enum ExitReason {
        /** 未触发任何保险阀，继续下一轮。 */
        WITHIN_BUDGET,

        /**
         * 累计 input + output token 超过 {@code tokenBudget}。
         *
         * <p><b>默认不启用</b>（{@code Integer.MAX_VALUE}）。长上下文模型配合套餐用户，
         * 固定 token 墙会把正常的长任务掐死；CI、无人值守或严格成本控制场景用
         * {@link #PROP_TOKEN_BUDGET} 显式开。</p>
         */
        TOKEN_BUDGET_EXCEEDED,

        /**
         * 工具调用签名构成重复的循环节，判定为原地打转。
         *
         * <p><b>唯一默认生效的保险阀</b>，也是不设轮数上限之后的主要防护。判据不是
         * 「跑了多少轮」而是「最近若干轮有没有构成周期」，所以 20 轮各不相同的正经任务
         * 永不触发，而从第 3 轮开始交替打转的第 6 轮就会命中。详见
         * {@link #recordToolCalls(java.util.List)}。</p>
         *
         * <p>返回这个值**不代表必须立刻收尾**：调用方应先用
         * {@link #consumeStagnationNudge()} 提醒模型一次（每次 run 只提醒一次），
         * 再次攒满循环节才真正走收尾。误杀比漏杀贵——正常的重试和轮询不该被当成死循环。</p>
         */
        STAGNATION_DETECTED,

        /**
         * 迭代轮数达到 {@code hardMaxIterations}。
         *
         * <p><b>主循环默认不启用</b>（{@code UNLIMITED_ITERATIONS}），需显式配
         * {@link #PROP_HARD_MAX_ITERATIONS}。容易混淆的是
         * {@code ReadOnlyExplorer.MAX_ITERATIONS = 12}——那是**子 Agent** 的上限，
         * 经 {@code setBudgetSupplier} 注入，和主循环无关。</p>
         */
        HARD_ITERATION_LIMIT
    }

    /** 系统属性名，同时是 /budget 命令和启动 -D 参数的唯一真源。 */
    public static final String PROP_TOKEN_BUDGET = "paicli.react.token.budget";
    public static final String PROP_STAGNATION_WINDOW = "paicli.react.stagnation.window";
    public static final String PROP_HARD_MAX_ITERATIONS = "paicli.react.hard.max.iterations";

    /** 停滞窗口的最小值，与构造器校验保持一致。 */
    public static final int MIN_STAGNATION_WINDOW = 2;

    public static final int DEFAULT_STAGNATION_WINDOW = 3;
    public static final int UNLIMITED_ITERATIONS = Integer.MAX_VALUE;
    private static final int DEFAULT_HARD_MAX_ITERATIONS = UNLIMITED_ITERATIONS;

    /** 停滞检测识别的最大循环节长度。超过 3 步的重复多半是正常工作流，再放大会误杀。 */
    public static final int MAX_STAGNATION_PERIOD = 3;

    /**
     * 模型本轮没有调用工具时记入窗口的占位签名。
     *
     * 只有在「无工具轮也继续循环」的场景下才会被压进窗口——当前唯一的来源是
     * {@link CompletionGate} 拦下了一次收尾。闸门自己会退化成
     * 「我完成了」→「还没」→「好的，我完成了」的纯文本对打，全程零工具调用，
     * 这个哨兵就是让那种循环也能攒出周期的唯一手段：不记哨兵而是跳过的话，
     * 签名窗口永远停在闸门介入之前的状态，怎么打转都攒不满。
     */
    private static final String NO_TOOL_SIGNATURE = "<no-tools>";

    /** 参数规范化专用：递归按键排序，消除键顺序与空白差异带来的假阴性。 */
    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    /**
     * 累计 {@code totalInputTokens + totalOutputTokens} 的上限，命中即 TOKEN_BUDGET_EXCEEDED。
     * 默认 {@code Integer.MAX_VALUE}，也就是**实质不限**——判定仍每轮照跑，只是永远不会成立。
     * 注意判据里不含 {@link #totalCachedInputTokens}，缓存命中不单独计费也不单独计数。
     */
    private final int tokenBudget;

    /**
     * 循环节需要**重复几次**才判定停滞，不是窗口里存几条签名。默认 3。
     *
     * 名字容易误导：真正的签名窗口容量是 {@code stagnationWindow * MAX_STAGNATION_PERIOD}
     * （见 {@link #signatureWindowCapacity()}），默认 9 条——检测周期 3 的循环需要 3×3 条历史才够。
     * 调大这个值同时放宽了「重复几次才算」和「窗口存多少」两件事。
     */
    private final int stagnationWindow;

    /**
     * 迭代轮数硬上限，默认 {@link #UNLIMITED_ITERATIONS}。
     *
     * 坑：{@link #hasHardIterationLimit()} 是拿它和 {@code UNLIMITED_ITERATIONS} 比**相等**来判断开没开，
     * 所以显式配 {@code -Dpaicli.react.hard.max.iterations=2147483647} 等于没配。
     * 另外别和 {@code ReadOnlyExplorer.MAX_ITERATIONS = 12} 混——那是子 Agent 的，跟主循环无关。
     */
    private final int hardMaxIterations;

    /**
     * 最近若干轮的工具调用签名，滑动窗口，容量 {@link #signatureWindowCapacity()}（默认 9）。
     *
     * 存的是 JSON 规范化之后的签名（递归按键排序），否则键顺序或空白差异会让同一个调用
     * 产生两个签名，纯假阴性。模型某轮没调工具时压入 {@link #NO_TOOL_SIGNATURE} 哨兵而不是跳过，
     * 否则「调用 → 解释两句 → 再调用」这种边说边重试的循环永远攒不满窗口。
     * {@link #consumeStagnationNudge()} 会整个清空它，给模型一个干净的重来起点。
     */
    private final Deque<String> recentToolSignatures = new ArrayDeque<>();

    /**
     * 本次 run 发起过的全部工具名，去重保序，<b>只增不删</b>——和会被淘汰的
     * {@link #recentToolSignatures} 不同，它要回答的是「整个 run 有没有做过某类操作」，
     * 供 {@link CompletionGate} 判定「声称改了文件但从没调用过写工具」。
     *
     * 记的是<b>发起</b>而非<b>执行成功</b>：HITL 拒绝或策略拦截的调用也算数。
     * 这是有意的——那些情况下模型看得到拒绝结果，它仍然声称成功属于另一类问题，
     * 不该由这个集合来兜。
     */
    private final Set<String> invokedToolNames = new LinkedHashSet<>();

    /**
     * 已进入的迭代轮次。{@link #beginIteration()} 前置自增，所以第一轮是 1 不是 0。
     * 只在 hardMaxIterations 显式开启时参与判定，默认情况下纯粹是给日志和状态栏看的计数器。
     */
    private int iteration;

    /**
     * 本次 run 累计的 input / output token，由 {@link #recordTokens} 累加，是 tokenBudget 的唯一判据。
     * 累加时用 {@code Math.max(0, ·)} 夹过——部分 provider 在流式结束前会给出缺失或负数的 usage 字段，
     * 让它们把累计值拉低比读到 0 更难查。
     */
    private int totalInputTokens;
    private int totalOutputTokens;

    /**
     * 命中 prompt cache 的 input token，**只统计不判定**：{@link #check()} 完全不看它。
     *
     * 不参与算术是因为口径随 provider 而异——OpenAI 兼容那套读的是
     * {@code prompt_tokens_details.cached_tokens}，属于 prompt_tokens 的子集；
     * Anthropic 读的是 {@code cache_read_input_tokens}，和 input_tokens 是并列字段。
     * 拿它去加减 totalInputTokens 会在某一类 provider 上重复计数。它只喂状态栏的 in/out/cache 展示。
     */
    private int totalCachedInputTokens;

    /**
     * 停滞状态，**粘性的**：{@link #detectStagnation()} 命中一次就置 true 并保持，
     * 之后每轮 {@link #check()} 都返回 STAGNATION_DETECTED，直到
     * {@link #consumeStagnationNudge()} 把它清掉。它不是「这一轮是否在打转」的瞬时判定。
     */
    private boolean stagnant;

    /**
     * 提醒机会是否已用掉，一次性闸门。AgentBudget 在 {@code Agent.run()} 里是局部变量，
     * 一次 run 一个实例，所以「每次 run 只提醒一次」就是靠这个字段落实的。
     * 置位之后再攒满循环节，{@link #consumeStagnationNudge()} 返回 false，调用方才真正走收尾。
     */
    private boolean stagnationNudged;

    public AgentBudget(int tokenBudget, int stagnationWindow, int hardMaxIterations) {
        if (tokenBudget <= 0) {
            throw new IllegalArgumentException("tokenBudget must be positive");
        }
        if (stagnationWindow < MIN_STAGNATION_WINDOW) {
            throw new IllegalArgumentException("stagnationWindow must be >= 2");
        }
        if (hardMaxIterations <= 0) {
            throw new IllegalArgumentException("hardMaxIterations must be positive");
        }
        this.tokenBudget = tokenBudget;
        this.stagnationWindow = stagnationWindow;
        this.hardMaxIterations = hardMaxIterations;
    }

    public static AgentBudget fromSystemProperties() {
        return fromLlmClient(null);
    }

    public static AgentBudget fromLlmClient(LlmClient llmClient) {
        // ContextProfile 仍按 80% × window 计算 agentTokenBudget，用于 /context 与 token stats 的"软提示"显示；
        // AgentBudget 默认不限制轮数，避免长上下文 + 套餐用户被固定轮数墙卡住。
        // 显式 -Dpaicli.react.token.budget=N / -Dpaicli.react.hard.max.iterations=N
        // 仍可为无人值守或成本敏感场景启用硬预算。
        return new AgentBudget(
                readIntProperty(PROP_TOKEN_BUDGET, Integer.MAX_VALUE),
                readIntProperty(PROP_STAGNATION_WINDOW, DEFAULT_STAGNATION_WINDOW),
                readIntProperty(PROP_HARD_MAX_ITERATIONS, DEFAULT_HARD_MAX_ITERATIONS)
        );
    }

    /** 进入新一轮迭代，返回当前轮次（从 1 开始）。 */
    public int beginIteration() {
        return ++iteration;
    }

    public void recordTokens(int inputTokens, int outputTokens) {
        recordTokens(inputTokens, outputTokens, 0);
    }

    public void recordTokens(int inputTokens, int outputTokens, int cachedInputTokens) {
        this.totalInputTokens += Math.max(0, inputTokens);
        this.totalOutputTokens += Math.max(0, outputTokens);
        this.totalCachedInputTokens += Math.max(0, cachedInputTokens);
    }

    /**
     * 记录本轮工具调用签名并判断是否进入停滞。
     *
     * 停滞条件：最近若干轮签名构成长度 1..{@link #MAX_STAGNATION_PERIOD} 的重复循环节，
     * 且该循环节重复了 stagnationWindow 次。周期 1 等价于历史上的"连续 N 轮完全相同"。
     * 一旦判定为停滞，状态会保持，后续 {@link #check()} 会返回 STAGNATION_DETECTED，
     * 直到 {@link #consumeStagnationNudge()} 消费掉这次提醒机会。
     *
     * 传入空列表不清空窗口，而是记一个哨兵签名——模型穿插一轮纯文本解释再继续重试，
     * 同样是打转。
     */
    public void recordToolCalls(List<LlmClient.ToolCall> toolCalls) {
        String signature = toolCalls == null || toolCalls.isEmpty()
                ? NO_TOOL_SIGNATURE
                : signatureOf(toolCalls);
        if (toolCalls != null) {
            for (LlmClient.ToolCall call : toolCalls) {
                if (call != null && call.name() != null && !call.name().isBlank()) {
                    invokedToolNames.add(call.name());
                }
            }
        }
        recentToolSignatures.addLast(signature);
        while (recentToolSignatures.size() > signatureWindowCapacity()) {
            recentToolSignatures.removeFirst();
        }
        // 命中状态
        if (detectStagnation()) {
            // 停滞状态
            stagnant = true;
        }
    }

    /**
     * 首次判定停滞时消费掉唯一一次提醒机会：清空停滞状态和签名窗口，让模型有个干净的重来机会。
     *
     * 调用方拿到 true 时应往对话历史里追加 {@link #stagnationNudgeInstruction()} 然后继续循环，
     * 而不是直接收尾。每次 run 只返回一次 true，之后再次攒满循环节就会真正触发收尾。
     */
    public boolean consumeStagnationNudge() {
        if (!stagnant || stagnationNudged) {
            return false;
        }
        stagnationNudged = true;
        stagnant = false;
        recentToolSignatures.clear();
        return true;
    }

    /** 提醒模型自己正在打转。措辞对齐 {@link #finalizationInstruction}，但不禁用工具。 */
    public String stagnationNudgeInstruction(int repeatedRounds) {
        return String.format(Locale.ROOT,
                "检测到你最近 %d 轮在重复同一组操作，结果没有推进。\n"
                        + "不要再重复上面的调用。请改变思路：换一个工具、换一个参数范围，"
                        + "或者直接说明你卡在哪里、缺什么信息。\n"
                        + "如果已经拿到足够信息，就直接给出结论，不要再调用工具。",
                repeatedRounds);
    }

    /** 检查窗口末尾是否存在重复了 stagnationWindow 次的循环节。 */
    private boolean detectStagnation() {
        List<String> window = new ArrayList<>(recentToolSignatures);
        int size = window.size();
        for (int period = 1; period <= MAX_STAGNATION_PERIOD; period++) { //循环节长度，最大3x
            int needed = period * stagnationWindow;  // 循环节需要重复的次数
            if (size < needed) {
                // 更大的周期需要更多历史，后面的也不可能满足
                break;
            }
            List<String> tail = window.subList(size - needed, size);
            boolean periodic = true;
            for (int i = period; i < needed; i++) {
                if (!tail.get(i).equals(tail.get(i - period))) {
                    periodic = false;
                    break;
                }
            }
            if (periodic) {
                return true;
            }
        }
        return false;
    }

    private int signatureWindowCapacity() {
        return stagnationWindow * MAX_STAGNATION_PERIOD;
    }

    public ExitReason check() {
        if (stagnant) {
            return ExitReason.STAGNATION_DETECTED;
        }
        if (totalInputTokens + totalOutputTokens >= tokenBudget) {
            return ExitReason.TOKEN_BUDGET_EXCEEDED;
        }
        if (hasHardIterationLimit() && iteration >= hardMaxIterations) {
            return ExitReason.HARD_ITERATION_LIMIT;
        }
        return ExitReason.WITHIN_BUDGET;
    }

    public int iteration() {
        return iteration;
    }

    public int totalInputTokens() {
        return totalInputTokens;
    }

    public int totalOutputTokens() {
        return totalOutputTokens;
    }

    public int totalCachedInputTokens() {
        return totalCachedInputTokens;
    }

    public int tokenBudget() {
        return tokenBudget;
    }

    public int hardMaxIterations() {
        return hardMaxIterations;
    }

    public boolean hasHardIterationLimit() {
        return hardMaxIterations != UNLIMITED_ITERATIONS;
    }

    public int stagnationWindow() {
        return stagnationWindow;
    }

    /** 本次 run 发起过的工具名（只增不删，含被拒绝的调用）。 */
    public Set<String> invokedToolNames() {
        return Collections.unmodifiableSet(invokedToolNames);
    }

    public String describeExit(ExitReason reason) {
        return switch (reason) {
            case WITHIN_BUDGET -> "未触发兜底条件";
            case TOKEN_BUDGET_EXCEEDED -> String.format(Locale.ROOT,
                    "Token 预算已用尽（%d / %d），将停止工具执行并收尾",
                    totalInputTokens + totalOutputTokens, tokenBudget);
            case STAGNATION_DETECTED -> String.format(Locale.ROOT,
                    "检测到工具调用重复了 %d 轮循环节，疑似死循环，将停止工具执行并收尾",
                    stagnationWindow);
            case HARD_ITERATION_LIMIT -> String.format(Locale.ROOT,
                    "达到显式硬轮数上限（%d），将停止工具执行并收尾", hardMaxIterations);
        };
    }

    /**
     * 构造预算命中后的单次无工具收尾指令。调用方必须在这次请求中传入空工具列表，
     * 防止模型再次进入工具循环。
     */
    public String finalizationInstruction(ExitReason reason) {
        return "执行预算安全阀已触发：" + describeExit(reason) + "。\n"
                + "不要再调用任何工具。请只基于当前会话和已有工具结果，给出最佳努力的部分完成结果。\n"
                + "必须明确说明：1. 已完成；2. 已验证；3. 未完成或阻塞；4. 建议下一步。\n"
                + "不得声称任务已经全部完成。";
    }

    private static String signatureOf(List<LlmClient.ToolCall> toolCalls) {
        StringBuilder sb = new StringBuilder();
        for (LlmClient.ToolCall tc : toolCalls) {
            sb.append(tc.name())
                    .append('|')
                    .append(canonicalizeArguments(tc.arguments()))
                    .append(';');
        }
        return sb.toString();
    }

    /**
     * 把参数 JSON 规范化成键有序、无多余空白的形式，让 {@code {"path":"a","n":1}} 和
     * {@code {"n":1, "path":"a"}} 得到同一个签名。
     *
     * 模型偶尔会生成非法 JSON，这时退回原始字符串——签名只是用来比对是否重复，
     * 不能因为解析失败让整个 Agent 循环崩掉。
     */
    private static String canonicalizeArguments(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return "";
        }
        try {
            return CANONICAL_MAPPER.writeValueAsString(
                    CANONICAL_MAPPER.readValue(argumentsJson, Object.class));
        } catch (Exception e) {
            return argumentsJson;
        }
    }

    private static int readIntProperty(String key, int defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed <= 0) {
                return defaultValue;
            }
            // 停滞窗口低于 2 会让构造器抛异常，退回默认比让整个 run 崩掉更合适。
            if (PROP_STAGNATION_WINDOW.equals(key) && parsed < MIN_STAGNATION_WINDOW) {
                return defaultValue;
            }
            return parsed;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}

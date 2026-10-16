package com.paicli.memory;

import com.paicli.llm.LlmClient;
import com.paicli.runtime.CancellationContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 压缩 ReAct 主循环里的 {@code conversationHistory}（即 {@code List<LlmClient.Message>}）。
 *
 * 这是**唯一**的一道压缩，压的就是 Agent 实际发给 LLM 的消息列表。
 *
 * 曾经还有第二道：第 3 期 Memory 假设"LLM 调用从 shortTermMemory 重建消息"，于是维护了一份
 * 与 conversationHistory 并行的短期记忆「记事本」并单独压缩它。但 Agent 实际直接维护
 * conversationHistory，那道压缩从未缩短过真正发给 LLM 的 token，只是在压一个模型看不见的
 * 副本——记事本连同 ContextCompressor 已于 2026-09-07 删除。
 *
 * 算法：
 * 1. 估算 conversationHistory 当前 token，未达 trigger 直接返回
 * 2. 先把最近 3 步之前、超过 4000 字符的工具结果裁成「开头 + 省略说明 + 结尾」（不调模型）；
 *    裁完降到 trigger 以下就到此为止，不做摘要
 * 3. 找出所有 user message 的索引；保留最近 retainRecentRounds 个 user 起算的尾部
 * 4. 把开头的 system 之后、splitIdx 之前的全部消息交给 LLM 摘要，三种方式（见 {@link SummaryMode}）：
 *    默认拼成文字（工具结果每条只截一小段），超过单次输入上限截断、只摘前面；map-reduce 超上限时分段摘要再合并；
 *    整段发送则把这段消息原样发出去、末尾追加一条「请总结」
 * 5. 重建：[开头的全部 system] + [摘要区里捞出来的 system] +
 *         [user("[已压缩的历史对话摘要]\n" + summary)] +
 *         [assistant("好的，已了解上下文。请继续。")] + [尾部保留消息]
 *
 * 关键约束：
 * - 分割点必然落在 user message 边界，避免切断 tool_call / tool_result 的成对协议。
 * - <b>system 消息一条都不能进摘要区。</b>这是本类唯一承重的安全属性：工具白名单、路径约束、
 *   审批规则都写在 system prompt 里，一旦被摘要，它们就从「指令」降级成「对以前发生过什么的转述」，
 *   而且整个过程是静默的——compact() 照样返回 true，日志照样打压缩前后的 token 数，
 *   provider 收到没有 system 的请求也不会报错。所以这里宁可少压一点也要把它们原样留住。
 */
public class ConversationHistoryCompactor {

    private static final Logger log = LoggerFactory.getLogger(ConversationHistoryCompactor.class);

    private static final int DEFAULT_RETAIN_RECENT_ROUNDS = 3;
    /** 单次摘要调用的输入上限（字符）。map-reduce 打开时也是每段长度的下限。 */
    static final int MAX_SUMMARY_INPUT_CHARS = 60_000;

    /**
     * 压缩前先裁较早的大工具结果，最近这几步（一步 = 一次模型调用和它发起的那批工具）的结果原样不动。
     * 按步数而不是按用户消息数：一个长任务往往只有一条用户消息，按用户消息数会把整个任务都算成「最近」，
     * 一条都裁不到，而长任务恰恰是最需要裁的时候。
     */
    static final int PRUNE_KEEP_RECENT_TOOL_STEPS = 3;
    /** 超过这个长度的较早工具结果才裁；裁完的长度一定小于它，所以重复裁不会再变。 */
    static final int PRUNE_THRESHOLD_CHARS = 4_000;
    static final int PRUNE_HEAD_CHARS = 2_000;
    static final int PRUNE_TAIL_CHARS = 1_000;
    /**
     * 拼摘要原文时每条工具结果只截一小段。摘要只需要「调了什么、核心结果是什么」；原文全拼进去，
     * 读文件的结果会把 MAX_SUMMARY_INPUT_CHARS 占满，后面用户说的约束被截掉（实测过）。
     */
    static final int SUMMARY_TOOL_RESULT_HEAD_CHARS = 800;
    static final int SUMMARY_TOOL_RESULT_TAIL_CHARS = 400;

    /**
     * 摘要方式：{@code -Dpaicli.compaction.summary=truncate|mapreduce|full}，或环境变量
     * {@code PAICLI_COMPACTION_SUMMARY}，系统属性优先，默认 {@link SummaryMode#TRUNCATE}。
     */
    public static final String PROP_SUMMARY_MODE = "paicli.compaction.summary";
    static final String ENV_SUMMARY_MODE = "PAICLI_COMPACTION_SUMMARY";

    /**
     * 摘要怎么做。三种方式压的是同一段旧对话，重建出来的结构也一样（system + 摘要 + 最近几轮），
     * 差别只在「摘要请求里装什么」。三者的提示词保留要求和输出格式一致，对比得出的差别才算方式本身的。
     */
    public enum SummaryMode {
        /**
         * 默认。旧对话拼成一段文字（工具结果每条只截一小段），单独发一次摘要请求；
         * 超过 {@link #MAX_SUMMARY_INPUT_CHARS} 就截断——丢掉的是摘要区里<b>较新</b>的那一段，
         * 紧挨着保留下来的最近几轮。真走到摘要这一步时原文几乎总是超上限的：先裁剪都降不到阈值以下。
         */
        TRUNCATE,
        /**
         * 拼法同上；超过上限时按时间顺序切段，每段单独摘要（map），再合成一份（reduce）。
         * 每段原文都有模型看过，调用次数变成「段数 + 1」。没超上限时和 TRUNCATE 逐字相同。
         */
        MAP_REDUCE,
        /**
         * 不拼文字：把开头 system 到切分点之前的消息<b>原样</b>发出去，末尾追加一条「请总结」。
         * 模型看到全部原文（工具结果也不截），前缀和主对话刚发过的逐字相同，能命中提示词缓存。
         * 输入接近整个窗口，失败时退回 TRUNCATE。
         */
        FULL;

        /** 没设或认不出来都按 TRUNCATE：拼错一个字不该悄悄换成更贵的方式。 */
        static SummaryMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return TRUNCATE;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "mapreduce", "map-reduce", "map_reduce" -> MAP_REDUCE;
                case "full", "whole" -> FULL;
                case "truncate", "default" -> TRUNCATE;
                default -> {
                    log.warn("unknown {}={}, falling back to truncate", PROP_SUMMARY_MODE, raw);
                    yield TRUNCATE;
                }
            };
        }

        /** 系统属性优先，其次环境变量。 */
        static SummaryMode fromSettings(String property, String env) {
            return parse(property != null && !property.isBlank() ? property : env);
        }
    }
    /**
     * 最多切几段。原文再长就把每段加长，而不是继续多切：段数决定调用次数和等待时间。
     * 每段的长度下限是 {@link #MAX_SUMMARY_INPUT_CHARS}，和单次摘要的输入上限一致。
     * 加长不会超出模型窗口：原文是从装得进窗口的历史里截出来的，分成 16 段后每段远小于窗口。
     */
    static final int MAX_MAP_CHUNKS = 16;
    /** 分段摘要的并发数，和并行工具调用的上限一致。 */
    static final int MAP_PARALLELISM = 4;
    /** 各段摘要拼起来仍超过输入上限时，最多再合并几层，之后截断兜底。 */
    static final int MAX_REDUCE_LEVELS = 3;

    private static final AtomicInteger MAP_THREAD_SEQ = new AtomicInteger();

    private static final String SUMMARY_SYSTEM_PROMPT = "你是一个对话摘要助手，只输出摘要本身，不输出元描述。";

    private static final String SUMMARY_PROMPT = """
            请把下面的对话历史压缩成简明摘要，保留：
            1. 用户提出的关键诉求与目标
            2. Agent 已经完成的关键操作（哪些工具调用了什么、返回了什么核心结果）
            3. 已经达成的共识或结论
            4. 仍未解决的问题或待办

            不要复述每条原文，不要列举所有工具调用，不要保留无关闲聊。
            输出 1-3 段中文，不要用列表，不要加任何前缀或元描述。

            === 待压缩的对话 ===
            %s
            === 待压缩的对话（结束）===
            """;

    /**
     * 分段摘要（map）。四项保留内容和 {@link #SUMMARY_PROMPT} 一字不差，只多交代「这是第几段」——
     * 两种方式的差别只该来自「模型看没看到全部原文」，不能混进提示词改动，否则对比不出开关本身的效果。
     */
    private static final String MAP_PROMPT = """
            下面是一段较长的对话历史按时间顺序切开后的第 %1$d 部分（共 %2$d 部分）。请只为这一部分写摘要，保留：
            1. 用户提出的关键诉求与目标
            2. Agent 已经完成的关键操作（哪些工具调用了什么、返回了什么核心结果）
            3. 已经达成的共识或结论
            4. 仍未解决的问题或待办

            只写这一部分里出现的内容，不要推测其他部分。
            不要复述每条原文，不要列举所有工具调用，不要保留无关闲聊。
            输出 1-3 段中文，不要用列表，不要加任何前缀或元描述。

            === 待压缩的对话（第 %1$d/%2$d 部分）===
            %3$s
            === 待压缩的对话（第 %1$d/%2$d 部分，结束）===
            """;

    /**
     * 合并（reduce）。输出要求和 {@link #SUMMARY_PROMPT} 相同；多出来的「以后面的为准」是合并这一步本身需要的：
     * 单次摘要时模型按顺序读完全文，自然知道哪个说法是最新的；分段以后每段只知道自己那部分，
     * 前一段的「待办」可能在后一段里已经做完。
     */
    private static final String REDUCE_PROMPT = """
            下面是同一段对话历史按时间顺序切成 %1$d 部分后，各部分分别写出的摘要。请把它们合并成一份完整的摘要，保留：
            1. 用户提出的关键诉求与目标
            2. Agent 已经完成的关键操作（哪些工具调用了什么、返回了什么核心结果）
            3. 已经达成的共识或结论
            4. 仍未解决的问题或待办

            各部分按时间先后排列。后面的部分改动了前面的决定、数值或待办状态时，以后面的为准，
            不要把已经被取代的旧说法当成现状。
            不要复述每条原文，不要列举所有工具调用，不要保留无关闲聊。
            输出 1-3 段中文，不要用列表，不要加任何前缀或元描述。

            === 各部分摘要（按时间顺序）===
            %2$s
            === 各部分摘要（结束）===
            """;

    /**
     * 整段发送时追加在对话末尾的那条指令。四项保留内容和输出格式与 {@link #SUMMARY_PROMPT} 一字不差；
     * 多出来的「停下手头的任务，不要调用任何工具」是因为这次请求带着 agent 自己的 system prompt，
     * 不说的话模型可能接着干活而不是写摘要。
     */
    private static final String FULL_PROMPT = """
            请先停下手头的任务，不要调用任何工具。把上面这段对话历史压缩成简明摘要，保留：
            1. 用户提出的关键诉求与目标
            2. Agent 已经完成的关键操作（哪些工具调用了什么、返回了什么核心结果）
            3. 已经达成的共识或结论
            4. 仍未解决的问题或待办

            不要复述每条原文，不要列举所有工具调用，不要保留无关闲聊。
            输出 1-3 段中文，不要用列表，不要加任何前缀或元描述。
            """;

    private volatile LlmClient llmClient;
    private final int retainRecentRounds;
    private final SummaryMode summaryMode;

    public ConversationHistoryCompactor(LlmClient llmClient) {
        this(llmClient, DEFAULT_RETAIN_RECENT_ROUNDS);
    }

    public ConversationHistoryCompactor(LlmClient llmClient, int retainRecentRounds) {
        this(llmClient, retainRecentRounds, SummaryMode.fromSettings(
                System.getProperty(PROP_SUMMARY_MODE), System.getenv(ENV_SUMMARY_MODE)));
    }

    /** 显式指定摘要方式，不读设置。评测要在同一个进程里对比几种方式时用。 */
    public ConversationHistoryCompactor(LlmClient llmClient, int retainRecentRounds, SummaryMode summaryMode) {
        this.llmClient = llmClient;
        this.retainRecentRounds = Math.max(1, retainRecentRounds);
        this.summaryMode = summaryMode == null ? SummaryMode.TRUNCATE : summaryMode;
    }

    public void setLlmClient(LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    /**
     * 一次压缩实际做了什么。裁剪不调模型、对话原样还在；摘要会丢细节。给用户的提示要分开说。
     *
     * @param summaryParts 摘要分了几段：0 = 没做摘要，1 = 一次摘完，大于 1 = map-reduce 分段摘要后合并
     */
    public record Outcome(int prunedToolResults, boolean summarized, int summaryParts) {
        static final Outcome NONE = new Outcome(0, false, 0);

        public boolean changed() {
            return prunedToolResults > 0 || summarized;
        }

        /** 接在「上下文接近窗口上限，」后面的那半句。 */
        public String describe() {
            String summary = summaryParts > 1
                    ? "把早期对话分 " + summaryParts + " 段摘要后合并为一份"
                    : "把早期对话压缩为摘要";
            if (summarized && prunedToolResults > 0) {
                return "已裁剪 " + prunedToolResults + " 条较早的工具结果，并" + summary + "后继续";
            }
            if (summarized) {
                return "已" + summary + "后继续";
            }
            return "已裁剪 " + prunedToolResults + " 条较早的工具结果后继续，对话没有压缩成摘要";
        }
    }

    /**
     * 评估并按需压缩 history，原地修改。
     *
     * @param history       Agent 主循环的 conversationHistory，调用结束后可能被替换为更短列表
     * @param triggerTokens 触发压缩的 token 阈值（通常是 ContextProfile.compressionTriggerTokens()）
     * @return 是否改动了 history（裁剪或摘要）
     */
    public boolean compactIfNeeded(List<LlmClient.Message> history, int triggerTokens) {
        return compactWhenNeeded(history, triggerTokens).changed();
    }

    /** 同 {@link #compactIfNeeded}，但返回具体做了什么，调用方据此给用户准确的提示。 */
    public Outcome compactWhenNeeded(List<LlmClient.Message> history, int triggerTokens) {
        return compact(history, triggerTokens, false, retainRecentRounds);
    }

    /**
     * 手动压缩 history，跳过 token 阈值判断，但仍保留最近轮次和 user 边界切割保护。
     *
     * @param history Agent 主循环的 conversationHistory，调用结束后可能被替换为更短列表
     * @return 是否改动了 history（裁剪或摘要）
     */
    public boolean compactNow(List<LlmClient.Message> history) {
        return compact(history, 0, true, 1).changed();
    }

    private Outcome compact(List<LlmClient.Message> history, int triggerTokens, boolean force, int retainRounds) {
        if (history == null || history.isEmpty()) return Outcome.NONE;
        int currentTokens = TokenBudget.estimateMessagesTokens(history);
        if (!force && currentTokens < triggerTokens) return Outcome.NONE;

        // 整段发送要和主对话刚发过的前缀逐字相同才能命中提示词缓存，裁剪会改掉其中的工具结果，
        // 所以先留一份裁剪之前的样子。裁剪只改正文、不改条数和顺序，下标两边通用。
        List<LlmClient.Message> beforePrune = summaryMode == SummaryMode.FULL ? new ArrayList<>(history) : null;

        // 先裁较早的大工具结果：不调模型、几乎没有成本，裁完常常就降到阈值以下，不必再做一次有损的摘要。
        // 只在超阈值时才裁：改动历史会让提示词缓存从改动处失效，平时不能动。
        int pruned = pruneOldToolResults(history);
        if (pruned > 0) {
            int afterPrune = TokenBudget.estimateMessagesTokens(history);
            log.info("pruned {} older tool result(s) before compaction: tokens {} -> {}",
                    pruned, currentTokens, afterPrune);
            if (!force && afterPrune < triggerTokens) {
                return new Outcome(pruned, false, 0);
            }
        }
        int summaryParts = summarizeOldRounds(history, retainRounds, beforePrune == null ? history : beforePrune);
        return new Outcome(pruned, summaryParts > 0, summaryParts);
    }

    /**
     * 把最近 {@link #PRUNE_KEEP_RECENT_TOOL_STEPS} 步之前、超过阈值的工具结果裁成「开头 + 省略说明 + 结尾」，原地修改。
     *
     * <p>只改结果正文：工具调用、调用 id、消息条数和顺序都不动，调用和结果仍然成对——
     * 拆开或删掉调用，下一次请求会被接口拒绝。完整原文还在会话账本里。</p>
     *
     * @return 裁了几条
     */
    static int pruneOldToolResults(List<LlmClient.Message> history) {
        int pruned = 0;
        int newerToolSteps = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            LlmClient.Message message = history.get(i);
            if ("assistant".equals(message.role()) && message.toolCalls() != null && !message.toolCalls().isEmpty()) {
                newerToolSteps++;
                continue;
            }
            if (!"tool".equals(message.role()) || newerToolSteps < PRUNE_KEEP_RECENT_TOOL_STEPS) {
                continue;
            }
            String content = message.content();
            if (content == null || content.length() <= PRUNE_THRESHOLD_CHARS
                    || (message.contentParts() != null && !message.contentParts().isEmpty())) {
                continue;
            }
            String kept = headAndTail(content, PRUNE_HEAD_CHARS, PRUNE_TAIL_CHARS,
                    "这条较早的工具结果已裁剪", "需要完整内容时重新调用工具获取");
            history.set(i, new LlmClient.Message(message.role(), kept, message.reasoningContent(),
                    message.toolCalls(), message.toolCallId(), message.contentParts()));
            pruned++;
        }
        return pruned;
    }

    /** 保留开头和结尾、中间换成省略说明。按码点切，不把 emoji 这类字符劈成两半。 */
    static String headAndTail(String text, int headChars, int tailChars, String label, String hint) {
        int total = text.codePointCount(0, text.length());
        if (total <= headChars + tailChars) {
            return text;
        }
        int headEnd = text.offsetByCodePoints(0, headChars);
        int tailStart = text.offsetByCodePoints(0, total - tailChars);
        return text.substring(0, headEnd)
                + "\n\n...(" + label + "：省略中间 " + (total - headChars - tailChars) + " 字符，原文共 " + total
                + " 字符" + (hint == null ? "" : "；" + hint) + ")...\n\n"
                + text.substring(tailStart);
    }

    /**
     * @param unpruned 裁剪之前的 history（没裁剪时就是 history 本身），整段发送用它拼请求
     * @return 摘要分了几段；0 表示这次没有做摘要（轮次不够、调用失败或返回空），history 原样未动
     */
    private int summarizeOldRounds(List<LlmClient.Message> history, int retainRounds,
                                   List<LlmClient.Message> unpruned) {
        int currentTokens = TokenBudget.estimateMessagesTokens(history);

        // 数出开头连续的 system 消息，而不是只看 index 0。
        // 只看 index 0 的话：前面被插入任何一条非 system 消息，systemEnd 就变成 0，
        // 真正的 system prompt 落进摘要区被静默吃掉；中间多出来的第二条 system 也一样看不见。
        int systemEnd = 0;
        while (systemEnd < history.size() && "system".equals(history.get(systemEnd).role())) {
            systemEnd++;
        }

        List<Integer> userIndices = new ArrayList<>();
        for (int i = systemEnd; i < history.size(); i++) {
            if ("user".equals(history.get(i).role())) {
                userIndices.add(i);
            }
        }
        // 要保留的最近对话的轮数
        int effectiveRetainRounds = Math.max(1, retainRounds);
        if (userIndices.size() <= effectiveRetainRounds) {
            log.info("compactIfNeeded skip: only {} user turns, < retain {}",
                    userIndices.size(), effectiveRetainRounds);
            return 0;
        }

        int splitIdx = userIndices.get(userIndices.size() - effectiveRetainRounds);
        if (splitIdx <= systemEnd) return 0;

        // 摘要区里如果还夹着 system 消息（开头那段之后又被插进来的），把它们提出来原样保留。
        // 少压几个 token 的代价，远低于丢掉一条承重约束。
        List<LlmClient.Message> strandedSystem = new ArrayList<>();
        List<LlmClient.Message> oldMsgs = new ArrayList<>();
        for (LlmClient.Message message : history.subList(systemEnd, splitIdx)) {
            if ("system".equals(message.role())) {
                strandedSystem.add(message);
            } else {
                oldMsgs.add(message);
            }
        }
        if (!strandedSystem.isEmpty()) {
            log.warn("found {} system message(s) outside the leading block; preserving them verbatim "
                    + "instead of summarizing. 这说明有调用方在历史中间插入了 system 消息，"
                    + "违反了「system 只在开头」的约定，应当修正调用方。", strandedSystem.size());
        }
        // 纯防御：按构造 history[systemEnd] 不可能是 system，所以只要 splitIdx > systemEnd，
        // 摘要区就一定含非 system 消息，这条到不了。留着是为了将来改切割规则时不至于裸奔。
        if (oldMsgs.isEmpty()) return 0;

        String summary;
        try {
            summary = summaryMode == SummaryMode.FULL
                    ? summarizeWholeConversation(unpruned.subList(0, splitIdx), oldMsgs)
                    : summarize(oldMsgs);
        } catch (IOException e) {
            log.warn("conversation summary LLM call failed; skip compaction", e);
            return 0;
        }
        if (summary == null || summary.isBlank()) {
            log.warn("conversation summary returned empty; skip compaction");
            return 0;
        }
        int summaryParts = plannedSummaryParts(oldMsgs);

        List<LlmClient.Message> rebuilt = new ArrayList<>();
        for (int i = 0; i < systemEnd; i++) {
            rebuilt.add(history.get(i));
        }
        // 捞出来的 system 紧跟在开头那段后面：先摆全部指令，再摆「之前发生过什么」，顺序才读得通。
        rebuilt.addAll(strandedSystem);
        rebuilt.add(LlmClient.Message.user("[已压缩的历史对话摘要]\n" + summary.trim()));
        rebuilt.add(LlmClient.Message.assistant("好的，我已了解之前的上下文，请继续。"));
        rebuilt.addAll(history.subList(splitIdx, history.size()));

        int afterTokens = TokenBudget.estimateMessagesTokens(rebuilt);
        replaceInPlace(history, rebuilt);
        log.info(String.format(Locale.ROOT,
                "compacted conversationHistory: tokens %d -> %d, messages %d -> %d, summary chars %d, parts %d",
                currentTokens, afterTokens, userIndices.size() + systemEnd /* 估值 */, rebuilt.size(),
                summary.length(), summaryParts));
        return summaryParts;
    }

    /**
     * 原地把 history 的内容换成 rebuilt，失败时回滚到原样。
     *
     * <p>裸写 {@code clear()} 后跟 {@code addAll()} 有一个很短但真实的窗口：两者之间抛出任何
     * Throwable，调用方那个<b>长生命周期</b>的 conversationHistory 就停在空列表上。进程还活着，
     * 于是下一轮 run 会从「只有一条 system prompt」重新开始——整段对话静默蒸发，
     * 用户看到的是「它突然失忆了」，而日志里只有一条压缩失败的 warn，对不上号。</p>
     *
     * <p>现实中的触发源是 {@code addAll} 内部分配数组时 OOM。概率不高（{@code ArrayList.clear()}
     * 不缩容，而 rebuilt 的元素数通常比原来少，多半不需要扩容），但代价是丢掉全部上下文，
     * 不值得赌。</p>
     *
     * <p>捕获的是 {@code Throwable} 而不是 {@code Exception}：这里真正要防的 OOM 是 Error，
     * {@code catch (Exception)} 根本接不住。回滚之后原样抛出——
     * 上层 {@code CancelSupport.runWithCancelSupport} 的 {@code future.get()} 会把它裹进 ExecutionException
     * 转成一条「执行失败」，会话继续，而历史是完整的。吞掉反而更糟：循环会带着没压过的历史
     * 继续调 LLM，大概率撞上下文上限，还把真正的故障藏了。</p>
     */
    private static void replaceInPlace(List<LlmClient.Message> history, List<LlmClient.Message> rebuilt) {
        List<LlmClient.Message> previous = new ArrayList<>(history);
        try {
            history.clear();
            history.addAll(rebuilt);
        } catch (Throwable failure) {
            try {
                history.clear();
                history.addAll(previous);
            } catch (Throwable rollbackFailure) {
                // 回滚自己也炸了（同一个 OOM 现场很可能如此）。原始异常更有诊断价值，
                // 把回滚失败挂成 suppressed，不要让它顶替掉。
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
    }

    /**
     * 整段发送（{@link SummaryMode#FULL}）：把开头 system 到切分点之前的消息原样发出去，末尾追加一条总结指令。
     *
     * <p>不带工具定义，模型只能输出文字——和预算收尾（{@code finalizePartialResult}）那次调用是同一个做法，
     * 各家接口都接受「历史里有工具调用、这次不带工具」。这种方式的输入接近整个窗口，比另外两种更容易
     * 撞上窗口或超时，所以失败或返回空时退回单次摘要：退回去至少还能压下来，比整次放弃强。
     * 被取消的不退回，没必要在 ESC 之后再发一次。</p>
     *
     * @param prefix  裁剪之前、从开头 system 到切分点之前的消息，和主对话发过的逐字相同
     * @param oldMsgs 摘要区里的非 system 消息，退回单次摘要时用
     */
    protected String summarizeWholeConversation(List<LlmClient.Message> prefix, List<LlmClient.Message> oldMsgs)
            throws IOException {
        LlmClient client = llmClient;
        if (client == null) {
            throw new IOException("LLM client not configured");
        }
        List<LlmClient.Message> request = new ArrayList<>(prefix.size() + 1);
        request.addAll(prefix);
        request.add(LlmClient.Message.user(FULL_PROMPT));
        try {
            LlmClient.ChatResponse response = client.chat(request, List.of());
            String content = response == null ? null : response.content();
            if (content != null && !content.isBlank()) {
                return content;
            }
            log.warn("whole-conversation summary returned empty; falling back to single-pass summary");
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            if (CancellationContext.isCancelled()) {
                throw new InterruptedIOException("任务已取消，不再退回单次摘要");
            }
            log.warn("whole-conversation summary failed ({}); falling back to single-pass summary", e.toString());
        }
        return summarize(oldMsgs);
    }

    /**
     * 真正调 LLM 摘要。包可见以便测试通过子类替换。
     *
     * <p>原文没超过 {@link #MAX_SUMMARY_INPUT_CHARS}，或者不是 map-reduce：一次调用，超长部分截断。
     * 超过上限且是 map-reduce：分段摘要再合并，任何一段失败都整体失败（抛 IOException），
     * 由调用方放弃这次压缩、history 原样不动——缺一段的摘要比不压缩更糟，它会静默丢掉那一段。</p>
     */
    protected String summarize(List<LlmClient.Message> messages) throws IOException {
        // 读一次：用户中途切换模型时，同一次压缩的各段仍用同一个模型。
        LlmClient client = llmClient;
        if (client == null) {
            throw new IOException("LLM client not configured");
        }
        List<String> entries = renderEntries(messages);
        int totalChars = totalLength(entries);
        if (summaryMode != SummaryMode.MAP_REDUCE || totalChars <= MAX_SUMMARY_INPUT_CHARS) {
            return requestSummary(client, String.format(SUMMARY_PROMPT, singlePassTranscript(entries)));
        }

        List<String> chunks = splitIntoChunks(groupIntoSteps(messages, entries), totalChars);
        if (chunks.size() == 1) {
            // 只有一步、而且这一步本身超长被截取过：按整段对话摘要即可，用不着合并。
            return requestSummary(client, String.format(SUMMARY_PROMPT, chunks.get(0)));
        }
        log.info("map-reduce summary: transcript {} chars -> {} chunks", totalChars, chunks.size());
        List<String> mapPrompts = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            mapPrompts.add(String.format(MAP_PROMPT, i + 1, chunks.size(), chunks.get(i)));
        }
        return reduce(client, requestAll(client, mapPrompts));
    }

    /** 这次摘要会分几段。不调模型，只给用户提示用；和 {@link #summarize} 走同一套切分。 */
    int plannedSummaryParts(List<LlmClient.Message> messages) {
        if (summaryMode != SummaryMode.MAP_REDUCE) {
            return 1;
        }
        List<String> entries = renderEntries(messages);
        int totalChars = totalLength(entries);
        if (totalChars <= MAX_SUMMARY_INPUT_CHARS) {
            return 1;
        }
        return splitIntoChunks(groupIntoSteps(messages, entries), totalChars).size();
    }

    /** 每条消息拼成摘要原文里的一条记录。 */
    private static List<String> renderEntries(List<LlmClient.Message> messages) {
        List<String> entries = new ArrayList<>(messages.size());
        for (LlmClient.Message m : messages) {
            StringBuilder sb = new StringBuilder();
            sb.append(m.role().toUpperCase(Locale.ROOT)).append(": ");
            if (m.content() != null) {
                // 工具结果只截一小段：用户和模型说的话原样保留，不能被大段文件内容挤出输入上限。
                sb.append("tool".equals(m.role())
                        ? headAndTail(m.content(), SUMMARY_TOOL_RESULT_HEAD_CHARS, SUMMARY_TOOL_RESULT_TAIL_CHARS,
                                "工具结果已截取", null)
                        : m.content());
            }
            if (m.toolCalls() != null) {
                for (LlmClient.ToolCall tc : m.toolCalls()) {
                    sb.append("\n  TOOL_CALL ").append(tc.name())
                            .append(": ").append(tc.arguments());
                }
            }
            sb.append("\n\n");
            entries.add(sb.toString());
        }
        return entries;
    }

    private static int totalLength(List<String> parts) {
        int total = 0;
        for (String part : parts) {
            total += part.length();
        }
        return total;
    }

    /** 一次摘完：超过上限就截断，保留前面、丢掉后面。这是开关关着时的行为，逐字节保持原样。 */
    private static String singlePassTranscript(List<String> entries) {
        StringBuilder sb = new StringBuilder();
        for (String entry : entries) {
            sb.append(entry);
            if (sb.length() > MAX_SUMMARY_INPUT_CHARS) {
                sb.append("...(超长内容已截断)\n");
                break;
            }
        }
        return sb.toString();
    }

    /**
     * 按「一步」归组：发起工具调用的 assistant 和紧跟着的工具结果放在同一组，切段时不拆开。
     * 拆开的话，后一段开头是一串不知道由什么调用产生的结果，那一段的摘要说不清它们是干什么的。
     */
    static List<String> groupIntoSteps(List<LlmClient.Message> messages, List<String> entries) {
        List<String> units = new ArrayList<>();
        StringBuilder step = null;
        for (int i = 0; i < messages.size(); i++) {
            LlmClient.Message m = messages.get(i);
            String entry = entries.get(i);
            if ("tool".equals(m.role()) && step != null) {
                step.append(entry);
                continue;
            }
            if (step != null) {
                units.add(step.toString());
                step = null;
            }
            if ("assistant".equals(m.role()) && m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                step = new StringBuilder(entry);
            } else {
                units.add(entry);
            }
        }
        if (step != null) {
            units.add(step.toString());
        }
        return units;
    }

    /**
     * 按时间顺序切段，各段长度尽量接近，每段不超过段长上限。
     * 单独一步就超过上限的（比如粘进来的大段日志、写入大文件的参数），截成开头 + 结尾放进一段，不丢整步。
     */
    static List<String> splitIntoChunks(List<String> units, int totalChars) {
        int chunkLimit = Math.max(MAX_SUMMARY_INPUT_CHARS, ceilDiv(totalChars, MAX_MAP_CHUNKS));
        int target = ceilDiv(totalChars, ceilDiv(totalChars, chunkLimit));
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String unit : units) {
            String piece = unit.length() <= chunkLimit
                    ? unit
                    : headAndTail(unit, chunkLimit / 2, chunkLimit / 4, "这一步的记录过长，已截取", null);
            if (current.length() > 0
                    && (current.length() >= target || current.length() + piece.length() > chunkLimit)) {
                chunks.add(current.toString());
                current.setLength(0);
            }
            current.append(piece);
        }
        if (current.length() > 0) {
            chunks.add(current.toString());
        }
        return chunks;
    }

    /**
     * 把各段摘要合成一份。拼起来仍超过输入上限时（模型没守住篇幅要求），先把相邻几段合并成一份，
     * 一层层往上收，最多 {@link #MAX_REDUCE_LEVELS} 层，再不行就截断兜底。
     */
    private String reduce(LlmClient client, List<String> partials) throws IOException {
        List<String> level = partials;
        for (int depth = 1; depth < MAX_REDUCE_LEVELS && level.size() > 1
                && joinedPartialsLength(level) > MAX_SUMMARY_INPUT_CHARS; depth++) {
            List<List<String>> groups = groupUnderLimit(level, MAX_SUMMARY_INPUT_CHARS);
            if (groups.size() == level.size()) {
                break; // 每段单独就超上限，再分组也合不动
            }
            List<String> prompts = new ArrayList<>();
            for (List<String> group : groups) {
                prompts.add(String.format(REDUCE_PROMPT, group.size(), joinPartials(group)));
            }
            log.info("map-reduce summary: partials too long, collapsing {} -> {}", level.size(), groups.size());
            level = requestAll(client, prompts);
        }
        if (level.size() == 1) {
            return level.get(0);
        }
        String joined = joinPartials(level);
        if (joined.length() > MAX_SUMMARY_INPUT_CHARS) {
            log.warn("map-reduce summary: {} partials still {} chars after collapsing; truncating reduce input",
                    level.size(), joined.length());
            joined = headAndTail(joined, MAX_SUMMARY_INPUT_CHARS / 2, MAX_SUMMARY_INPUT_CHARS / 2 - 200,
                    "各部分摘要过长，已截取", null);
        }
        return requestSummary(client, String.format(REDUCE_PROMPT, level.size(), joined));
    }

    private static List<List<String>> groupUnderLimit(List<String> partials, int limit) {
        List<List<String>> groups = new ArrayList<>();
        List<String> current = new ArrayList<>();
        for (String partial : partials) {
            List<String> candidate = new ArrayList<>(current);
            candidate.add(partial);
            if (!current.isEmpty() && joinedPartialsLength(candidate) > limit) {
                groups.add(current);
                current = new ArrayList<>();
            }
            current.add(partial);
        }
        if (!current.isEmpty()) {
            groups.add(current);
        }
        return groups;
    }

    private static String joinPartials(List<String> partials) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < partials.size(); i++) {
            if (i > 0) {
                sb.append("\n\n");
            }
            sb.append("【第 ").append(i + 1).append(" 部分】\n").append(partials.get(i).trim());
        }
        return sb.toString();
    }

    private static int joinedPartialsLength(List<String> partials) {
        return joinPartials(partials).length();
    }

    /**
     * 并发发出一批摘要请求，结果按提交顺序返回。全有或全无：任何一个失败、返回空或任务被取消，
     * 整批作废、没开始的不再发。
     */
    private static List<String> requestAll(LlmClient client, List<String> prompts) throws IOException {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(MAP_PARALLELISM, prompts.size()), runnable -> {
            Thread thread = new Thread(runnable, "paicli-compaction-map-" + MAP_THREAD_SEQ.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<String>> futures = new ArrayList<>(prompts.size());
            for (String prompt : prompts) {
                futures.add(pool.submit(() -> {
                    // 用户按了 ESC：还没轮到的段不再发，省得取消之后还在后台烧调用。
                    if (CancellationContext.isCancelled()) {
                        throw new InterruptedIOException("任务已取消，不再发起分段摘要");
                    }
                    String summary = requestSummary(client, prompt);
                    if (summary == null || summary.isBlank()) {
                        throw new IOException("分段摘要返回了空内容");
                    }
                    return summary.trim();
                }));
            }
            List<String> results = new ArrayList<>(prompts.size());
            for (Future<String> future : futures) {
                results.add(future.get());
            }
            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("分段摘要被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException("分段摘要失败：" + cause, cause);
        } finally {
            pool.shutdownNow();
        }
    }

    private static String requestSummary(LlmClient client, String prompt) throws IOException {
        List<LlmClient.Message> req = List.of(
                LlmClient.Message.system(SUMMARY_SYSTEM_PROMPT),
                LlmClient.Message.user(prompt)
        );
        LlmClient.ChatResponse response = client.chat(req, null);
        return response == null ? null : response.content();
    }

    private static int ceilDiv(int dividend, int divisor) {
        return (dividend + divisor - 1) / divisor;
    }

    public SummaryMode summaryMode() {
        return summaryMode;
    }

    public int retainRecentRounds() {
        return retainRecentRounds;
    }
}

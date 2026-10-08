package com.paicli.memory;

import com.paicli.llm.LlmClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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
 * 4. 把开头的 system 之后、splitIdx 之前的全部消息喂给 LLM 摘要（其中的工具结果每条只截一小段）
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
    private static final int MAX_SUMMARY_INPUT_CHARS = 60_000;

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

    private LlmClient llmClient;
    private final int retainRecentRounds;

    public ConversationHistoryCompactor(LlmClient llmClient) {
        this(llmClient, DEFAULT_RETAIN_RECENT_ROUNDS);
    }

    public ConversationHistoryCompactor(LlmClient llmClient, int retainRecentRounds) {
        this.llmClient = llmClient;
        this.retainRecentRounds = Math.max(1, retainRecentRounds);
    }

    public void setLlmClient(LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    /**
     * 一次压缩实际做了什么。裁剪不调模型、对话原样还在；摘要会丢细节。给用户的提示要分开说。
     */
    public record Outcome(int prunedToolResults, boolean summarized) {
        static final Outcome NONE = new Outcome(0, false);

        public boolean changed() {
            return prunedToolResults > 0 || summarized;
        }

        /** 接在「上下文接近窗口上限，」后面的那半句。 */
        public String describe() {
            if (summarized && prunedToolResults > 0) {
                return "已裁剪 " + prunedToolResults + " 条较早的工具结果，并把早期对话压缩为摘要后继续";
            }
            if (summarized) {
                return "已把早期对话压缩为摘要后继续";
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

        // 先裁较早的大工具结果：不调模型、几乎没有成本，裁完常常就降到阈值以下，不必再做一次有损的摘要。
        // 只在超阈值时才裁：改动历史会让提示词缓存从改动处失效，平时不能动。
        int pruned = pruneOldToolResults(history);
        if (pruned > 0) {
            int afterPrune = TokenBudget.estimateMessagesTokens(history);
            log.info("pruned {} older tool result(s) before compaction: tokens {} -> {}",
                    pruned, currentTokens, afterPrune);
            if (!force && afterPrune < triggerTokens) {
                return new Outcome(pruned, false);
            }
        }
        return new Outcome(pruned, summarizeOldRounds(history, retainRounds));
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

    private boolean summarizeOldRounds(List<LlmClient.Message> history, int retainRounds) {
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
            return false;
        }

        int splitIdx = userIndices.get(userIndices.size() - effectiveRetainRounds);
        if (splitIdx <= systemEnd) return false;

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
        if (oldMsgs.isEmpty()) return false;

        String summary;
        try {
            summary = summarize(oldMsgs);
        } catch (IOException e) {
            log.warn("conversation summary LLM call failed; skip compaction", e);
            return false;
        }
        if (summary == null || summary.isBlank()) {
            log.warn("conversation summary returned empty; skip compaction");
            return false;
        }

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
                "compacted conversationHistory: tokens %d -> %d, messages %d -> %d, summary chars %d",
                currentTokens, afterTokens, userIndices.size() + systemEnd /* 估值 */, rebuilt.size(),
                summary.length()));
        return true;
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
     * 上层 {@code Main.runWithCancelSupport} 的 {@code future.get()} 会把它裹进 ExecutionException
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
     * 真正调 LLM 摘要。包可见以便测试通过子类替换。
     */
    protected String summarize(List<LlmClient.Message> messages) throws IOException {
        if (llmClient == null) {
            throw new IOException("LLM client not configured");
        }
        StringBuilder sb = new StringBuilder();
        for (LlmClient.Message m : messages) {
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
            if (sb.length() > MAX_SUMMARY_INPUT_CHARS) {
                sb.append("...(超长内容已截断)\n");
                break;
            }
        }
        String prompt = String.format(SUMMARY_PROMPT, sb.toString());
        List<LlmClient.Message> req = List.of(
                LlmClient.Message.system("你是一个对话摘要助手，只输出摘要本身，不输出元描述。"),
                LlmClient.Message.user(prompt)
        );
        LlmClient.ChatResponse response = llmClient.chat(req, null);
        return response == null ? null : response.content();
    }

    public int retainRecentRounds() {
        return retainRecentRounds;
    }
}

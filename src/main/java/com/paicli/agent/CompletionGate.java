package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.prompt.PromptRepository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型不再调用工具时的收尾闸门。
 *
 * <p>两条执行路径（主 Agent、只读子 Agent）原本的退出条件都是「本轮没有 tool_calls」。这个判据本身站得住——
 * tool-calling 协议里「返回文本」就是模型表达「我说完了」的唯一方式——但它一个信号扛了两个语义：
 * <b>模型认为自己不需要工具了</b>，和<b>任务确实完成了</b>。两者只在模型既诚实又有能力时重合，
 * 分叉的时候没有任何东西接着，run 直接就结束了。</p>
 *
 * <p>本类不改退出判据，只在它生效之前插一道客观检查：拿到「要收尾了」的信号后先问一句
 * 「客观上做完了吗」，没做完就往历史里注入一条说明并让循环再跑一轮。所有判据都只看
 * <b>本次 run 的既成事实</b>（调用过哪些工具、正文长什么样），不额外调模型，不猜意图。</p>
 *
 * <h2>与停滞检测的关系</h2>
 * <p>闸门放行失败的那一轮，调用方必须调用 {@code budget.recordToolCalls(null)}，
 * 把 {@link AgentBudget} 的 {@code <no-tools>} 哨兵压进签名窗口。这正是哨兵存在的理由：
 * 闸门自己可能退化成「我完成了」→「还没」→「好的，我完成了」的纯文本对打，全程零工具调用，
 * 只有哨兵能把这种循环记成周期。两道刹车互相独立：闸门管「该不该放行」，
 * 停滞检测管「是不是在原地打转」。</p>
 *
 * <p>除此之外闸门自己还有硬上限 {@link #maxInterventions()}（默认 3），
 * 每条规则另有各自的单次上限，保证最坏情况下也只多跑常数轮。</p>
 *
 * <h2>配置</h2>
 * <ul>
 *   <li>{@code paicli.react.completion.gate=off} 整体关闭，退回「无工具即退出」的老行为</li>
 *   <li>{@code paicli.react.completion.gate.selfcheck=on} 打开自检轮（默认关，因为它给每次
 *       收尾都多加一次 LLM 调用，简单问答也不例外）</li>
 *   <li>{@code paicli.react.completion.gate.max=N} 单次 run 的最大干预次数</li>
 * </ul>
 */
public final class CompletionGate {

    public static final String PROP_ENABLED = "paicli.react.completion.gate";
    public static final String PROP_SELF_CHECK = "paicli.react.completion.gate.selfcheck";
    public static final String PROP_MAX_INTERVENTIONS = "paicli.react.completion.gate.max";

    public static final int DEFAULT_MAX_INTERVENTIONS = 3;

    /**
     * 闸门规则。声明顺序即判定优先级：先处理「这一轮根本没产出」，
     * 再处理「产出的东西形式不对」，最后才看「内容对不对得上事实」。
     */
    public enum Rule {
        /**
         * 本轮既没有工具调用，正文也是空的。
         *
         * <p>成因通常是流式中断但没抛异常，或者模型吐出的 tool_call 分片缺 id 被
         * {@code buildToolCalls()} 丢弃——两种都表现为「什么都没回来」。
         * 老行为是把这个空值当最终答案返回，用户看到一个空回答。</p>
         */
        EMPTY_RESPONSE,

        /**
         * 模型把工具调用当成正文吐了出来，而不是走 tool-calling 通道。
         *
         * <p>弱一点的 provider 上很常见：正文是一段 {@code {"name":"read_file","arguments":{...}}}，
         * 协议层看到的 tool_calls 却是空的。老行为是把这段 JSON 当最终答案交给用户。</p>
         */
        TEXTUAL_TOOL_CALL,

        /**
         * 正文声称做了改动或验证，但本次 run 从未调用过对应类别的工具。
         *
         * <p>这是「幻觉完成」最容易抓的形态：声称「已修改文件并跑通测试」，
         * 而整个 run 的工具调用记录里没有任何写入或执行。判据只用既成事实，不做语义理解。</p>
         */
        UNVERIFIED_CLAIM,

        /**
         * 收尾前追加一轮自检。<b>默认关闭</b>——它给每一次收尾都多加一次 LLM 调用，
         * 「你好」这种问答也不例外，开销和收益不成比例。适合无人值守或对准确性要求高的批跑。
         */
        SELF_CHECK
    }

    /** 闸门可以看到的、本次 run 的既成事实。全部来自调用方已有的状态，不额外查询。 */
    public record Facts(
            String content,
            Set<String> invokedToolNames,
            Set<String> availableToolNames) {

        public Facts {
            invokedToolNames = invokedToolNames == null ? Set.of() : Set.copyOf(invokedToolNames);
            availableToolNames = availableToolNames == null ? Set.of() : Set.copyOf(availableToolNames);
        }

        public static Facts of(String content,
                               Collection<String> invokedToolNames,
                               List<LlmClient.Tool> availableTools) {
            Set<String> available = new LinkedHashSet<>();
            if (availableTools != null) {
                for (LlmClient.Tool tool : availableTools) {
                    if (tool != null && tool.name() != null) {
                        available.add(tool.name());
                    }
                }
            }
            return new Facts(content,
                    invokedToolNames == null ? Set.of() : new LinkedHashSet<>(invokedToolNames),
                    available);
        }
    }

    /**
     * 闸门判定结果。{@code accepted=true} 表示放行收尾；否则调用方应把 {@link #instruction()}
     * 作为 user 消息追加到历史、记一次 {@code <no-tools>} 哨兵，然后继续循环。
     */
    public record Decision(boolean accepted, Rule rule, String instruction, String actorTag) {

        private static final Decision ACCEPTED = new Decision(true, null, null, null);

        /**
         * 每条闸门提示的开头。提示是以 user 消息注入的，不说明来源的话模型会当成用户在质疑它，
         * 最后一条回复就变成对「质疑」的答辩——2026-10-12 第三层评测里实际发生过，交付出去的只剩答辩。
         */
        static final String ORIGIN_NOTE = PromptRepository.loadBuiltinRequired("agent/completion/origin.md");

        public static Decision accept() {
            return ACCEPTED;
        }

        static Decision reject(Rule rule, String instruction) {
            return new Decision(false, rule, ORIGIN_NOTE + instruction,
                    "completion_gate_" + rule.name().toLowerCase(Locale.ROOT));
        }
    }

    /**
     * 工具调用被写成正文时的识别模式：形如 {@code "name": "read_file"} 的键值对。
     * 单独匹配工具名远远不够——本仓库自己就是个 Agent CLI，正常回答里提到 {@code read_file}
     * 再平常不过，必须连 JSON 键一起匹配才不会误伤。
     */
    private static final Pattern TOOL_NAME_IN_JSON = Pattern.compile(
            "\"(?:name|tool|tool_name|function)\"\\s*:\\s*\"([A-Za-z0-9_]+)\"");

    /** 去掉正文首尾的代码围栏，便于判断「整段就是一个 JSON」。 */
    private static final Pattern CODE_FENCE = Pattern.compile("(?s)^\\s*```[a-zA-Z0-9_-]*\\s*(.*?)\\s*```\\s*$");

    /** 声称做了变更。只列完成时态，「我将要修改」不算。 */
    private static final Pattern MUTATION_CLAIM = Pattern.compile(
            "已(?:创建|新建|写入|修改|更新|删除|重命名|保存|生成|添加|移除)"
                    + "|(?:创建|新建|写入|修改|更新|删除|重命名|保存|生成|添加|移除)了"
                    + "|已经(?:创建|新建|写入|修改|更新|删除|保存|生成)");

    /** 声称做了验证。 */
    private static final Pattern VERIFICATION_CLAIM = Pattern.compile(
            "测试(?:已)?通过|跑(?:了|过|通)(?:一下)?测试|已验证|验证通过|编译通过|构建成功|运行成功|执行成功");

    /**
     * 引号和代码里的字眼是在「提到」这些词，不是声称自己做过——比如解释闸门本身时会写出「已修改 / 测试通过」。
     * 换成空格而不是删掉，免得前后两段拼出一个新词。
     */
    private static final Pattern QUOTED_SPAN = Pattern.compile(
            "(?s)```.*?```|`[^`\\n]*`|「[^」\\n]*」|『[^』\\n]*』|“[^”\\n]*”|\"[^\"\\n]*\"");

    /** 条件分句里的完成时是假设，不是声称：「如果只修改了 parser，补全里就看不见」。 */
    private static final Pattern CONDITIONAL = Pattern.compile("如果|假如|假设|倘若|要是|一旦|只要|万一|若(?!干)");

    /** 分句边界，条件词只管到它所在的分句。 */
    private static final String CLAUSE_DELIMITERS = "，,。；;！!？?\n";

    /**
     * 状态清单里的否定项。「测试通过/编译通过」没有否定项，仍然算声称。
     *
     * <p>「阻塞」是安全阀收尾提示词自己的说法（budget-finalization.md：已完成；已验证；未完成或阻塞；建议下一步）。
     * 模型转述时常把「未完成」省掉：2026-10-19 第三层评测里讲安全阀的回答写成「已完成/已验证/阻塞/建议下一步」，
     * 清单里再没有别的否定项，「已验证」又被拦了一次。</p>
     */
    private static final Pattern NEGATIVE_ITEM = Pattern.compile("未|没|失败|不|阻塞");

    /**
     * 具体日期：说法前面带日期，是在讲历史，不是这次运行做的。
     * 2026-10-19 第三层评测里，讲 /plan 来历的回答写「独立的 Plan-and-Execute……，2026-10-13 已删除」，被当成声称删过文件拦了下来。
     */
    private static final Pattern DATED = Pattern.compile(
            "\\d{4}\\s*-\\s*\\d{1,2}\\s*-\\s*\\d{1,2}|\\d{4}\\s*年\\s*\\d{1,2}\\s*月|\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日");

    /** 能产生变更的工具。{@code mcp__*} 不在列内，另行放行（见 {@link #hasOpaqueToolUse}）。 */
    private static final Set<String> MUTATION_TOOLS = Set.of(
            "write_file", "edit_file", "create_project", "execute_command", "revert_turn");

    /** 能产生验证证据的工具。 */
    private static final Set<String> VERIFICATION_TOOLS = Set.of("execute_command");

    private final Set<Rule> enabledRules;
    private final int maxInterventions;
    private final Map<Rule, Integer> firedCounts = new EnumMap<>(Rule.class);
    private int totalInterventions;

    public CompletionGate(Set<Rule> enabledRules, int maxInterventions) {
        this.enabledRules = enabledRules == null || enabledRules.isEmpty()
                ? EnumSet.noneOf(Rule.class)
                : EnumSet.copyOf(enabledRules);
        this.maxInterventions = Math.max(0, maxInterventions);
    }

    /** 读写路径（主 Agent，包括 /plan 的执行阶段）的默认闸门：四条规则，自检按系统属性决定。 */
    public static CompletionGate fromSystemProperties() {
        if (!enabled()) {
            return disabled();
        }
        EnumSet<Rule> rules = EnumSet.of(
                Rule.EMPTY_RESPONSE, Rule.TEXTUAL_TOOL_CALL, Rule.UNVERIFIED_CLAIM);
        if (selfCheckEnabled()) {
            rules.add(Rule.SELF_CHECK);
        }
        return new CompletionGate(rules, configuredMaxInterventions());
    }

    /**
     * 只读路径（SubAgent / ReadOnlyExplorer，以及 /plan 的规划阶段）的闸门。
     *
     * <p>不装 {@link Rule#UNVERIFIED_CLAIM}：子 Agent 的工具白名单里压根没有写入或执行工具，
     * 它声称「已修改」是提示词层面的问题，不是这道闸门该管的。也不装自检——
     * 子 Agent 的交付物只是一段摘要，再加一轮 LLM 调用不划算。</p>
     */
    public static CompletionGate readOnlyFromSystemProperties() {
        if (!enabled()) {
            return disabled();
        }
        return new CompletionGate(
                EnumSet.of(Rule.EMPTY_RESPONSE, Rule.TEXTUAL_TOOL_CALL),
                configuredMaxInterventions());
    }

    /** 永远放行的闸门，等价于改动之前的行为。测试和显式关闭都用它。 */
    public static CompletionGate disabled() {
        return new CompletionGate(EnumSet.noneOf(Rule.class), 0);
    }

    public int maxInterventions() {
        return maxInterventions;
    }

    public int totalInterventions() {
        return totalInterventions;
    }

    public boolean isEnabled() {
        return !enabledRules.isEmpty() && maxInterventions > 0;
    }

    /**
     * 判断这次「模型不再调用工具」能不能放行收尾。
     *
     * <p>调用点在两条路径各自的「无 tool_calls」分支里，位置在真正 return 之前。
     * 返回 {@code accepted=false} 时调用方负责：追加 instruction、记哨兵、继续循环。</p>
     */
    public Decision evaluate(Facts facts) {
        if (!isEnabled() || totalInterventions >= maxInterventions) {
            return Decision.accept();
        }
        String content = facts.content() == null ? "" : facts.content().trim();

        for (Rule rule : Rule.values()) {
            if (!enabledRules.contains(rule) || firedCounts.getOrDefault(rule, 0) >= 1) {
                continue;
            }
            String instruction = switch (rule) {
                case EMPTY_RESPONSE -> checkEmptyResponse(content);
                case TEXTUAL_TOOL_CALL -> checkTextualToolCall(content, facts);
                case UNVERIFIED_CLAIM -> checkUnverifiedClaim(content, facts);
                case SELF_CHECK -> checkSelfCheck(content);
            };
            if (instruction != null) {
                firedCounts.merge(rule, 1, Integer::sum);
                totalInterventions++;
                return Decision.reject(rule, instruction);
            }
        }
        return Decision.accept();
    }

    private String checkEmptyResponse(String content) {
        if (!content.isEmpty()) {
            return null;
        }
        return PromptRepository.loadBuiltinRequired("agent/completion/empty-response.md");
    }

    private String checkTextualToolCall(String content, Facts facts) {
        if (content.isEmpty() || facts.availableToolNames().isEmpty()) {
            return null;
        }
        String unfenced = stripCodeFence(content);
        // 只在「整段正文就是一个 JSON」时才判定。正常回答里引用一段工具调用示例来解释问题
        // 是完全合理的，那种情况正文不会以 { 或 [ 开头。
        if (!unfenced.startsWith("{") && !unfenced.startsWith("[")) {
            return null;
        }
        Matcher matcher = TOOL_NAME_IN_JSON.matcher(unfenced);
        while (matcher.find()) {
            String candidate = matcher.group(1);
            if (facts.availableToolNames().contains(candidate)) {
                return PromptRepository.renderBuiltinRequired("agent/completion/textual-tool-call.md",
                        Map.of("tool", candidate));
            }
        }
        return null;
    }

    private String checkUnverifiedClaim(String content, Facts facts) {
        if (content.isEmpty() || hasOpaqueToolUse(facts)) {
            return null;
        }
        String text = QUOTED_SPAN.matcher(content).replaceAll(" ");
        List<String> missing = new ArrayList<>();
        Set<String> phrases = new LinkedHashSet<>();
        if (noneInvoked(facts, MUTATION_TOOLS) && collectClaims(MUTATION_CLAIM, text, phrases)) {
            missing.add("写入或执行类工具（" + String.join(" / ", sorted(MUTATION_TOOLS)) + "）");
        }
        if (noneInvoked(facts, VERIFICATION_TOOLS) && collectClaims(VERIFICATION_CLAIM, text, phrases)) {
            missing.add("执行类工具（execute_command）");
        }
        if (missing.isEmpty()) {
            return null;
        }
        String invoked = facts.invokedToolNames().isEmpty()
                ? "（本次运行没有调用过任何工具）"
                : String.join(" / ", sorted(facts.invokedToolNames()));
        // 最后一句不能省：非交互入口（Runtime API、微信、评测）只交付最后一条回复。
        // 只要求「改说法」时，模型的最后一条回复往往只剩一段更正说明，前面那份完整回答就这样被换掉了。
        return PromptRepository.renderBuiltinRequired("agent/completion/unverified-claim.md",
                Map.of("phrases", String.join("」「", phrases),
                        "missing", String.join("，", missing), "invoked", invoked));
    }

    /**
     * 把正文里算作「声称做过」的说法收进 {@code into}（最多 3 个，够定位就行）；有一处算数就返回 true。
     *
     * <p>引号里的已经在调用前换掉了，这里再跳过三种只是在提到这些词的写法：带否定项的斜杠状态清单、
     * 条件分句里的假设、同一分句里前面带具体日期的历史陈述。2026-10-12 第三层评测里，讲停滞检测的回答转述收尾提示词
     * 「必须交代已完成/已验证/未完成/下一步」，就因为其中的「已验证」被拦，完整回答最后被换成了一段答辩。</p>
     */
    private static boolean collectClaims(Pattern pattern, String text, Set<String> into) {
        Matcher matcher = pattern.matcher(text);
        boolean found = false;
        while (matcher.find()) {
            if (isStatusList(text, matcher.start(), matcher.end()) || isConditional(text, matcher.start())
                    || isDated(text, matcher.start())) {
                continue;
            }
            found = true;
            if (into.size() < 3) {
                into.add(matcher.group());
            }
        }
        return found;
    }

    /**
     * 「已完成/已验证/未完成」这类状态清单：紧挨着斜杠（中间只隔空格），且同一分句里有否定项。
     * 只看斜杠会把「测试通过/编译通过」这种真声称也放过去。
     */
    private static boolean isStatusList(String text, int start, int end) {
        if (!isSlash(nearestNonBlank(text, start - 1, -1)) && !isSlash(nearestNonBlank(text, end, 1))) {
            return false;
        }
        return NEGATIVE_ITEM.matcher(text.substring(clauseStart(text, start), clauseEnd(text, end))).find();
    }

    private static char nearestNonBlank(String text, int from, int step) {
        for (int i = from; i >= 0 && i < text.length(); i += step) {
            char c = text.charAt(i);
            if (c != ' ' && c != '\t') {
                return c;
            }
        }
        return 0;
    }

    private static boolean isSlash(char c) {
        return c == '/' || c == '／';
    }

    /** 所在分句里、命中位置之前出现了条件词。 */
    private static boolean isConditional(String text, int matchStart) {
        return CONDITIONAL.matcher(text.substring(clauseStart(text, matchStart), matchStart)).find();
    }

    /** 所在分句里、命中位置之前出现了具体日期。只看同一分句：前一句带日期，后一句的「我已删除了……」照样算声称。 */
    private static boolean isDated(String text, int matchStart) {
        return DATED.matcher(text.substring(clauseStart(text, matchStart), matchStart)).find();
    }

    private static int clauseStart(String text, int from) {
        int i = from;
        while (i > 0 && CLAUSE_DELIMITERS.indexOf(text.charAt(i - 1)) < 0) {
            i--;
        }
        return i;
    }

    private static int clauseEnd(String text, int from) {
        int i = from;
        while (i < text.length() && CLAUSE_DELIMITERS.indexOf(text.charAt(i)) < 0) {
            i++;
        }
        return i;
    }

    private String checkSelfCheck(String content) {
        if (content.isEmpty()) {
            return null;
        }
        return PromptRepository.loadBuiltinRequired("agent/completion/self-check.md");
    }

    /**
     * 调用过 {@code mcp__*} 工具时直接放行 UNVERIFIED_CLAIM。
     * MCP 工具是动态注册的，本地无从知道某个 server 的某个 tool 到底会不会改文件，
     * 与其猜错不如不拦——误杀一次正常收尾的代价比漏掉一次幻觉高。
     */
    private boolean hasOpaqueToolUse(Facts facts) {
        return facts.invokedToolNames().stream().anyMatch(name -> name != null && name.startsWith("mcp__"));
    }

    private boolean noneInvoked(Facts facts, Set<String> candidates) {
        return facts.invokedToolNames().stream().noneMatch(candidates::contains);
    }

    private static List<String> sorted(Collection<String> values) {
        return values.stream().sorted().toList();
    }

    private static String stripCodeFence(String content) {
        Matcher matcher = CODE_FENCE.matcher(content);
        return matcher.matches() ? matcher.group(1).trim() : content;
    }

    private static boolean enabled() {
        return !"off".equalsIgnoreCase(trimmedProperty(PROP_ENABLED));
    }

    private static boolean selfCheckEnabled() {
        return "on".equalsIgnoreCase(trimmedProperty(PROP_SELF_CHECK));
    }

    private static int configuredMaxInterventions() {
        String raw = trimmedProperty(PROP_MAX_INTERVENTIONS);
        if (raw == null) {
            return DEFAULT_MAX_INTERVENTIONS;
        }
        try {
            int parsed = Integer.parseInt(raw);
            return parsed < 0 ? DEFAULT_MAX_INTERVENTIONS : parsed;
        } catch (NumberFormatException e) {
            return DEFAULT_MAX_INTERVENTIONS;
        }
    }

    private static String trimmedProperty(String key) {
        String raw = System.getProperty(key);
        return raw == null || raw.isBlank() ? null : raw.trim();
    }
}

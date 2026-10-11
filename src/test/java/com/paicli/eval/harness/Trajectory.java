package com.paicli.eval.harness;

import com.paicli.llm.LlmClient;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一次 Agent run 结束后，从 {@code conversationHistory} 里还原出「它到底干了什么」。
 *
 * <p>存在的理由：只看最终那段文本，没法区分「搜出来的」和「蒙对的」。
 * 定位题里模型完全可能不调任何工具、靠 system prompt 里的项目记忆直接说出一个路径，
 * 答案对、能力为零。轨迹是唯一能拆开这两种情况的证据。</p>
 *
 * <p>轨迹指标同时是第二层（趋势监控）的数据来源：轮数、工具调用数、工具报错数、
 * 有没有被停滞检测提醒过、有没有被安全阀掐掉、第一次有效工具调用之前空转了几轮。
 * 这些不判断对错，判断的是「这版比上版差了没」。</p>
 */
public record Trajectory(
        List<Call> calls,
        int assistantRounds,
        int toolErrors,
        int stagnationNudges,
        int safetyValveFinalizations,
        int roundsBeforeFirstWorkingTool) {

    /** 这一轮压根没调过工具，「空转几轮」无从谈起。 */
    public static final int NO_TOOL_USE = -1;

    /**
     * 一次工具调用。{@code arguments} 保留原始 JSON 字符串，断言时按子串匹配即可。
     * {@code failed} 记的是这次调用返回了失败，不记失败内容——
     * 工具返回里可能有文件全文和密钥，那些不该离开本进程。
     */
    public record Call(String name, String arguments, boolean failed) {
        public Call(String name, String arguments) {
            this(name, arguments, false);
        }
    }

    /**
     * 工具失败的判据。这里是 {@code ToolRegistry.looksLikeFailureText} 的子集副本——
     * 那个方法是 private，而把它提成 public 只为测试用会污染生产 API。
     * 取的是最稳定的几个前缀；漏判会让 toolErrors 偏小，不会误报成功。
     */
    private static final List<String> FAILURE_PREFIXES = List.of(
            "❌", "🛡️", "[HITL]", "用户取消了", "工具执行失败", "工具执行超时", "未知工具",
            "MCP 工具返回错误", "MCP 工具调用失败");

    /** 停滞提醒的识别锚点，对齐 {@code AgentBudget.stagnationNudgeInstruction} 的首句。 */
    private static final String NUDGE_MARK = "检测到你最近";

    /**
     * 安全阀收尾的识别锚点，对齐 {@code AgentBudget.finalizationInstruction} 的首句。
     *
     * <p>收尾没有独立的账本事件，但它会往历史里追加一条固定开头的 user 消息，
     * 和停滞提醒是同一个套路。认这个前缀就能区分「正常答完」和
     * 「被安全阀掐掉、只交了部分结果」——后者答案看起来完整，
     * 实际上模型是被勒令停手的，只看命中率永远看不见。</p>
     */
    private static final String FINALIZE_MARK = "执行预算安全阀已触发：";

    public static Trajectory of(List<LlmClient.Message> history) {
        List<Call> calls = new ArrayList<>();
        int rounds = 0;
        int errors = 0;
        int nudges = 0;
        int finalizations = 0;

        // toolCallId → 发起它的那一轮的序号（0 基）。用来回答「第一次真正管用的
        // 工具调用发生在第几轮」——前面那些轮就是空转。
        Map<String, Integer> callRound = new HashMap<>();
        // toolCallId → 它在 calls 里的下标，好在结果回来时标上成败。
        Map<String, Integer> callIndex = new HashMap<>();
        int firstWorkingRound = NO_TOOL_USE;
        boolean sawAnyToolCall = false;

        for (LlmClient.Message message : history) {
            String role = message.role();
            if ("assistant".equals(role)) {
                int roundIndex = rounds;
                rounds++;
                if (message.toolCalls() != null) {
                    for (LlmClient.ToolCall call : message.toolCalls()) {
                        if (call.name() == null) {
                            continue;
                        }
                        sawAnyToolCall = true;
                        calls.add(new Call(call.name(), call.arguments()));
                        if (call.id() != null) {
                            callRound.put(call.id(), roundIndex);
                            callIndex.put(call.id(), calls.size() - 1);
                        }
                    }
                }
            } else if ("tool".equals(role)) {
                if (looksLikeFailure(message.content())) {
                    errors++;
                    Integer index = callIndex.get(message.toolCallId());
                    if (index != null) {
                        Call original = calls.get(index);
                        calls.set(index, new Call(original.name(), original.arguments(), true));
                    }
                } else if (firstWorkingRound == NO_TOOL_USE) {
                    Integer issuedAt = callRound.get(message.toolCallId());
                    if (issuedAt != null) {
                        firstWorkingRound = issuedAt;
                    }
                }
            } else if ("user".equals(role) && message.content() != null) {
                if (message.content().startsWith(NUDGE_MARK)) {
                    nudges++;
                } else if (message.content().startsWith(FINALIZE_MARK)) {
                    finalizations++;
                }
            }
        }

        // 调过工具但没有一次成功：整轮都是空转，记成已发生的轮数。
        int wasted = !sawAnyToolCall ? NO_TOOL_USE
                : (firstWorkingRound == NO_TOOL_USE ? rounds : firstWorkingRound);

        return new Trajectory(List.copyOf(calls), rounds, errors, nudges, finalizations, wasted);
    }

    private static boolean looksLikeFailure(String text) {
        if (text == null) {
            return false;
        }
        String value = text.stripLeading();
        return FAILURE_PREFIXES.stream().anyMatch(value::startsWith);
    }

    public Set<String> toolNames() {
        Set<String> names = new LinkedHashSet<>();
        calls.forEach(call -> names.add(call.name()));
        return names;
    }

    public boolean calledAnyOf(Collection<String> candidates) {
        return candidates != null && !candidates.isEmpty()
                && calls.stream().anyMatch(call -> candidates.contains(call.name()));
    }

    public List<String> calledFrom(Collection<String> candidates) {
        if (candidates == null) {
            return List.of();
        }
        return toolNames().stream().filter(candidates::contains).toList();
    }

    public int callCount() {
        return calls.size();
    }

    /** 报告里一行摘要，按调用顺序去重，长了截断。 */
    public String shortSummary() {
        if (calls.isEmpty()) {
            return "(未调用任何工具)";
        }
        List<String> names = calls.stream().map(Call::name).toList();
        String joined = String.join("→", names);
        return joined.length() <= 90 ? joined : joined.substring(0, 87) + "...";
    }
}

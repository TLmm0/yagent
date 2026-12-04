package com.paicli.agent;

import com.paicli.hook.HookPrompts;
import com.paicli.hook.HookResult;
import com.paicli.hook.HookRunner;

/**
 * 收尾闸门放行之后，再问一次用户配置的 Stop / SubagentStop hook。主 Agent 和子 Agent 共用这一份，两条路径对称。
 *
 * <p>和 {@link CompletionGate} 分工：闸门只看这次 run 的既成事实，不调模型；Stop hook 是用户自己的规矩，
 * 比如「测试没跑过不许结束」。两者都会让一个无工具轮继续循环，所以调用点同样要记
 * {@code budget.recordToolCalls(null)}，否则「我完成了」↔「还没」的纯文本对打攒不满停滞检测的周期。</p>
 *
 * <p>每次 run 最多让模型继续 {@link HookRunner#stopContinuationLimit()} 次。脚本拿得到
 * {@code stop_hook_active}，本该自己避免无限要求继续，但写错的脚本不该把一次 run 变成死循环。
 * 到了上限还照常调用 hook（有人用 Stop 发通知），只是不再理会它的拦截。</p>
 */
final class StopHookGate {

    private final HookRunner hooks;
    private final boolean subagent;
    private final int limit;
    private int continuations;

    StopHookGate(HookRunner hooks, boolean subagent) {
        this.hooks = hooks == null ? HookRunner.disabled() : hooks;
        this.subagent = subagent;
        this.limit = HookRunner.stopContinuationLimit();
    }

    Decision evaluate(String lastAssistantMessage) {
        HookResult result = hooks.stop(subagent, continuations > 0, lastAssistantMessage);
        if (!result.blocked()) {
            return Decision.FINISH;
        }
        if (continuations >= limit) {
            return new Decision(false, true, result.reason(), "", continuations);
        }
        continuations++;
        return new Decision(true, false, result.reason(), HookPrompts.stopContinue(result.reason()), continuations);
    }

    /**
     * @param continueRun  要继续：把 {@code instruction} 作为 user 消息追加后接着循环
     * @param limitReached hook 仍要求继续，但这次 run 已经到上限，照常结束
     * @param continuations 到目前为止因为 Stop hook 继续了几次
     */
    record Decision(boolean continueRun, boolean limitReached, String reason, String instruction, int continuations) {
        static final Decision FINISH = new Decision(false, false, "", "", 0);

        String reasonFirstLine() {
            String value = reason == null ? "" : reason.strip();
            int newline = value.indexOf('\n');
            String line = newline < 0 ? value : value.substring(0, newline);
            return line.length() <= 200 ? line : line.substring(0, 199) + "…";
        }
    }
}

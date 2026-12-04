package com.paicli.hook;

/**
 * 一个事件上所有匹配的 hook 跑完后的汇总结果。
 *
 * @param blocked 是否被拦下（只对能拦截的事件有意义）
 * @param reason  拦下的原因，交给模型或用户
 * @param context 要注入的上下文；多条 hook 的输出按顺序拼在一起
 */
public record HookResult(boolean blocked, String reason, String context) {

    public static final HookResult NONE = new HookResult(false, "", "");

    public HookResult {
        reason = reason == null ? "" : reason.strip();
        context = context == null ? "" : context.strip();
    }

    public boolean hasContext() {
        return !context.isEmpty();
    }
}

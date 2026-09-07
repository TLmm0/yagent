package com.paicli.tool;

/**
 * 展开 {@code @mention} 之后、真正投喂给模型的那段内容。
 *
 * <p>它可能比 {@link SubmittedInput} 大几个数量级——一个 {@code @docs/} 就能带进
 * 80 个文件条目、每个最多 120KB。它进对话历史、进短期记忆、发给模型，
 * 但**不能用来推导任何权限**。</p>
 *
 * <p>两个类型的区分只有一个用途：让「授权只来自用户原文」这条不变量由编译器保证，
 * 而不是靠每个调用点的作者记得传对参数。见 {@link SubmittedInput}。</p>
 *
 * @param text 展开后的投喂内容；null 归一为空串
 */
public record ExpandedInput(String text) {

    public ExpandedInput {
        text = text == null ? "" : text;
    }

    public static ExpandedInput of(String text) {
        return new ExpandedInput(text);
    }

    /**
     * 没有发生展开的场景（TUI、微信通道、Runtime API、headless）：投喂内容就是提交原文。
     *
     * <p>刻意提供这个工厂而不是让调用方写 {@code new ExpandedInput(submitted.text())}——
     * 后者看起来像是在做类型转换，前者写明了"这里两者本来就相同"这个事实。</p>
     */
    public static ExpandedInput sameAs(SubmittedInput submitted) {
        return new ExpandedInput(submitted.text());
    }
}

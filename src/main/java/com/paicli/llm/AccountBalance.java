package com.paicli.llm;

/**
 * provider 侧的余额 / 配额查询结果。
 *
 * <p><b>各家能给的东西不一样，这个差异是本质的，不要在展示层抹平：</b></p>
 * <ul>
 *   <li>{@link Kind#AMOUNT} —— 真金额（DeepSeek / Kimi / StepFun）。可以说"还剩多少钱"。</li>
 *   <li>{@link Kind#QUOTA} —— 只有用量配额（GLM / MiniMax）。套餐制计费下根本不存在"余额"这个量，
 *       只有"这个周期还能用多少次"。把它显示成金额是骗人。</li>
 *   <li>{@link Kind#UNSUPPORTED} —— 该 provider 没有公开的查询接口（Anthropic 等）。
 *       这不是错误，不要渲染成红色失败。</li>
 *   <li>{@link Kind#ERROR} —— 有接口但这次没查成（网络 / 鉴权 / 响应变形）。</li>
 * </ul>
 *
 * @param provider 归一化后的 provider 名
 * @param kind     结果类型，决定展示口径
 * @param summary  一行摘要，状态栏和命令输出都用它
 * @param detail   可选的明细（赠金/充值拆分、按模型的配额列表），没有就是空串
 */
public record AccountBalance(String provider, Kind kind, String summary, String detail) {

    public enum Kind {
        AMOUNT,
        QUOTA,
        UNSUPPORTED,
        ERROR
    }

    public AccountBalance {
        provider = provider == null ? "" : provider;
        summary = summary == null ? "" : summary;
        detail = detail == null ? "" : detail;
    }

    public static AccountBalance amount(String provider, String summary, String detail) {
        return new AccountBalance(provider, Kind.AMOUNT, summary, detail);
    }

    public static AccountBalance quota(String provider, String summary, String detail) {
        return new AccountBalance(provider, Kind.QUOTA, summary, detail);
    }

    public static AccountBalance unsupported(String provider) {
        return new AccountBalance(provider, Kind.UNSUPPORTED,
                provider + " 没有公开的余额查询接口", "");
    }

    public static AccountBalance error(String provider, String reason) {
        return new AccountBalance(provider, Kind.ERROR, "查询失败: " + reason, "");
    }

    public boolean available() {
        return kind == Kind.AMOUNT || kind == Kind.QUOTA;
    }
}

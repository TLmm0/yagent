package com.paicli.tool;

/**
 * 用户**亲手提交**的那段原文，未经任何展开。
 *
 * <p>这是工具权限的唯一授权来源：{@link TurnToolPolicy#fromUserInput} 只认它。
 * {@code @path} 展开进来的文件正文、MCP resource 内容、工具返回结果都是**数据**，
 * 不是授权——一个被 {@code @} 进来的文件里写着 {@code https://evil.example}，
 * 不代表用户同意去访问它。</p>
 *
 * <p>做成独立类型而不是 String，是因为它和 {@link ExpandedInput} 在方法签名里相邻、
 * 又都是文本，靠参数名和调用方"记得别传反"维护不住。历史上已经漏过一次：
 * {@code Agent.storeExplicitBrowserMemoryHint} 曾经收到展开后的文本，
 * 导致 {@code @} 一个含 URL 的文件就能把浏览器登录态复用绑到该域名上。
 * 类型化之后，传反是编译错误而不是安全漏洞。</p>
 *
 * @param text 用户实际敲下并回车的内容；null 归一为空串
 */
public record SubmittedInput(String text) {

    public SubmittedInput {
        text = text == null ? "" : text;
    }

    public static SubmittedInput of(String text) {
        return new SubmittedInput(text);
    }

    public boolean isBlank() {
        return text.isBlank();
    }
}

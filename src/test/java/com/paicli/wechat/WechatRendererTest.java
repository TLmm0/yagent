package com.paicli.wechat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WechatRendererTest {
    /**
     * 微信不支持 markdown，标题和加粗标记要过滤掉。
     */
    @Test
    void filtersMarkdownHeadingsAndBold() {
        assertEquals("**标题**\n**加粗**", WechatRenderer.filterMarkdown("#标题\n** 加粗 **"));
    }

    /**
     * markdown 表格转成手机微信可读的排版。
     */
    @Test
    void formatsMarkdownTableForMobileWechat() {
        String markdown = """
                | API | 用途 |
                | --- | --- |
                | getupdates | 长轮询 |
                | sendmessage | 发送回复 |
                """;

        String expected = """
                - **getupdates**：长轮询
                - **sendmessage**：发送回复
                """.trim();

        assertEquals(expected, WechatRenderer.filterMarkdown(markdown));
    }

    /**
     * 把整段正文误包成代码块的围栏拆掉。
     * 模型有时会把普通回答包进 ``` 里，微信端显示成一坨等宽字体。
     */
    @Test
    void unwrapsProseFlowCodeFence() {
        String markdown = """
                ```
                用户发消息 → 微信服务器 → POST XML到你的服务器 URL → 你的服务器处理并返回 XML
                ```
                """;

        String expected = """
                用户发消息
                → 微信服务器
                → POST XML到你的服务器 URL
                → 你的服务器处理并返回 XML
                """.trim();
        assertEquals(expected, WechatRenderer.filterMarkdown(markdown));
    }

    /**
     * 真正的代码围栏要保留。
     * 与上一条是一对：拆错了会毁掉真代码的可读性。
     */
    @Test
    void preservesRealCodeFenceMarkers() {
        String markdown = """
                ```java
                System.out.println("hi");
                ```
                """;

        assertEquals(markdown.trim(), WechatRenderer.filterMarkdown(markdown));
    }

    /**
     * 微信不支持 markdown 图片语法，去掉。
     */
    @Test
    void removesUnsupportedImageMarkdown() {
        assertEquals("前后", WechatRenderer.filterMarkdown("前![alt](https://example.com/a.png)后"));
    }

    /**
     * 过深的标题层级降级处理。
     */
    @Test
    void downgradesUnsupportedDeepHeadings() {
        assertEquals("小标题\n**一级**", WechatRenderer.filterMarkdown("##### 小标题\n#一级"));
    }

    /**
     * 中文斜体标记去掉，加粗和行内代码保留。
     * 中文没有斜体字形，星号会原样显示成乱码般的符号。
     */
    @Test
    void stripsCjkItalicButKeepsBoldAndInlineCode() {
        assertEquals("中文强调 **加粗** `code` *ascii*",
                WechatRenderer.filterMarkdown("*中文强调* **加粗** `code` *ascii*"));
    }

    /**
     * 修正实际微信截图里出现过的畸形标题与加粗写法。
     * 回归用例：来自真实线上问题。
     */
    @Test
    void normalizesMalformedHeadingAndBoldFromWechatScreenshots() {
        assertEquals("**2.微信小程序接入核心流程：**",
                WechatRenderer.filterMarkdown("##2.微信小程序接入**核心流程： **"));
    }

    /**
     * 塌掉的表格转成键值列表，保证信息不丢。
     */
    @Test
    void convertsCollapsedMarkdownTableIntoKeyValueList() {
        String raw = "|---|---|| AppID / AppSecret |每个微信应用的身份凭证 || Access Token |调用服务端 API 的短期凭证 |";
        String expected = """
                - **AppID / AppSecret**：每个微信应用的身份凭证
                - **Access Token**：调用服务端 API 的短期凭证
                """.trim();
        assertEquals(expected, WechatRenderer.filterMarkdown(raw));
    }

    /**
     * 去掉 ANSI 颜色码和终端专用的回答标记。
     * 这些是给终端看的，发到微信是乱码。
     */
    @Test
    void stripsAnsiAndTerminalAnswerMarker() {
        String raw = "\u001B[1m\u001B[32m■\u001B[0m 你好";
        assertEquals("你好", WechatRenderer.filterMarkdown(raw));
    }

    /**
     * 推理过程和工具进度不发到微信。
     * 微信是消息通道，刷屏比信息量更伤体验。
     */
    @Test
    void doesNotRenderReasoningOrToolProgressToWechat() {
        List<String> sent = new ArrayList<>();
        WechatRenderer renderer = new WechatRenderer(sent::add);
        assertFalse(renderer.rendersReasoning());
        renderer.appendToolCalls(List.of(new com.paicli.llm.LlmClient.ToolCall(
                "1",
                new com.paicli.llm.LlmClient.ToolCall.Function("read_file", "{}")
        )));
        renderer.flushBuffer();
        assertTrue(sent.isEmpty());
    }

    /**
     * 缓冲到整轮结束再发，不逐字推送。
     */
    @Test
    void buffersUntilTurnCompletes() {
        List<String> sent = new ArrayList<>();
        WechatRenderer renderer = new WechatRenderer(sent::add);
        renderer.append("第一段\n\n");
        assertTrue(sent.isEmpty());
        renderer.flushBuffer();
        assertEquals(List.of("第一段"), sent);
    }

    /**
     * 超长输出按微信单条消息上限切分。
     */
    @Test
    void splitsLongOutputIntoWechatSizedChunks() {
        List<String> sent = new ArrayList<>();
        WechatRenderer renderer = new WechatRenderer(sent::add);
        renderer.append("a".repeat(WechatRenderer.MAX_CHARS + 100));
        renderer.flushBuffer();
        assertEquals(2, sent.size());
        assertTrue(sent.get(0).length() <= WechatRenderer.MAX_CHARS);
        assertFalse(sent.get(1).isBlank());
    }
}

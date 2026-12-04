package com.paicli.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TerminalMarkdownRendererTest {
    static {
        System.setProperty("paicli.render.color", "false");
    }

    /**
     * 标题、列表、表格、代码块渲染成终端友好文本。
     */
    @Test
    void rendersHeadingListTableAndCodeBlockToTerminalFriendlyText() {
        String markdown = """
                # 规划思考
                                
                1. **分析请求**
                - 列出当前目录
                                
                | 名称 | 说明 |
                | --- | --- |
                | src | 源码 |
                | pom.xml | Maven 配置 |
                                
                ```java
                System.out.println("hello");
                ```
                """;

        String rendered = TerminalMarkdownRenderer.render(markdown);

        assertTrue(rendered.contains("规划思考"));
        assertTrue(rendered.contains("1. 分析请求"));
        assertTrue(rendered.contains("- 列出当前目录"));
        assertTrue(rendered.contains("| 名称"));
        assertTrue(rendered.contains("| src"));
        assertTrue(rendered.contains("源码"));
        assertTrue(rendered.contains("┌─ code: java"));
        assertTrue(rendered.contains("└─ end"));
        assertTrue(rendered.contains("    System.out.println(\"hello\");"));
    }

    /**
     * 支持流式增量追加渲染。
     * 模型是逐字吐的，不能等全部到齐再渲染。
     */
    @Test
    void supportsIncrementalStreamingAppend() {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        java.io.PrintStream stream = new java.io.PrintStream(output);
        TerminalMarkdownRenderer renderer = new TerminalMarkdownRenderer(stream);

        renderer.append("## 标题\n- 第一");
        renderer.append("项\n- 第二项\n");
        renderer.finish();

        String rendered = output.toString();
        assertTrue(rendered.contains("标题"));
        assertTrue(rendered.contains("- 第一项"));
        assertTrue(rendered.contains("- 第二项"));
    }

    /**
     * 嵌套列表保持缩进层级。
     */
    @Test
    void preservesNestedListIndentation() {
        String markdown = """
                1. 总体分析
                  - 第一层补充
                    - 第二层补充
                """;

        String rendered = TerminalMarkdownRenderer.render(markdown);

        assertTrue(rendered.contains("1. 总体分析"));
        assertTrue(rendered.contains("  - 第一层补充"));
        assertTrue(rendered.contains("    - 第二层补充"));
    }

    /**
     * 超长两列表格退化成键值排版。
     */
    @Test
    void fallsBackToKeyValueLayoutForLongTwoColumnTable() {
        String markdown = """
                | 目录名 | 说明 |
                | --- | --- |
                | src/main/java/com/paicli | 这里存放 yagent 的主要 Java 源码实现与相关模块 |
                """;

        String rendered = TerminalMarkdownRenderer.render(markdown);

        assertTrue(rendered.contains("目录名 / 说明"));
        assertTrue(rendered.contains("- src/main/java/com/paicli"));
        assertTrue(rendered.contains("这里存放 yagent 的主要 Java 源码实现与相关模块"));
    }

    /**
     * 宽表格换行后仍不超过终端宽度。
     *
     * <p>断言必须按<b>显示宽度</b>量，不能用 {@code String.length()}：渲染结果里带 ANSI
     * 转义序列，而 {@code AnsiStyle.ENABLED} 是 {@code static final}，值在类首次加载时定死——
     * 于是这条断言的成败取决于哪个测试类先加载它，单独跑绿、全量跑红。
     * 那不是"共享状态污染"，是断言量错了东西：转义序列不占终端列宽。</p>
     */
    @Test
    void wrapsWideMultiColumnTableInsideTerminalWidth() {
        String markdown = """
                | 特性 | StepFun (Step) | Kimi | GLM | DeepSeek |
                | --- | --- | --- | --- | --- |
                | 基础 URL | https://api.stepfun.com/v1 | https://api.moonshot.ai/v1 | 动态选择（glm-5v用多模态API，其他用编码API） | https://api.deepseek.com/chat/completions |
                | 推理能力 | ✅（需配置 reasoningformat="deepseek-style"） | ✅（需发送推理历史） | ✅ | ✅ |
                """;

        String rendered = TerminalMarkdownRenderer.render(markdown, 72);

        assertTrue(rendered.contains("| 特性"));
        assertFalse(rendered.contains("https://api.deepseek.com/chat/completions |"));
        for (String line : rendered.split("\\R")) {
            String plain = stripAnsi(line);
            assertTrue(plain.length() <= 72,
                    "line exceeds table width (" + plain.length() + "): " + plain);
        }
    }

    /** 去掉 CSI 转义序列，只留真正占列宽的字符。 */
    private static String stripAnsi(String text) {
        return text == null ? "" : text.replaceAll("\\u001B\\[[0-9;]*m", "");
    }

    /**
     * 列数多到每列分不到可读宽度时，放弃框表，改成逐行块。
     *
     * <p>之前会一路压到 MIN_TABLE_CELL_WIDTH=4：宽度"合法"了，但每个单元格被切成
     * 三四个字符的碎片，中文一个字占 2 列、4 列宽只放得下 2 个字，整屏不可读。</p>
     */
    @Test
    void tableTooWideToBeLegibleFallsBackToRowBlocks() {
        StringBuilder header = new StringBuilder("|");
        StringBuilder sep = new StringBuilder("|");
        StringBuilder row = new StringBuilder("|");
        for (int i = 0; i < 14; i++) {
            header.append(" 列").append(i).append(" |");
            sep.append(" --- |");
            row.append(" 值").append(i).append("内容 |");
        }
        String rendered = TerminalMarkdownRenderer.render(
                header + "\n" + sep + "\n" + row + "\n", 100);

        assertFalse(rendered.contains("+----"), "不该再画框表: " + rendered);
        assertTrue(rendered.contains("▸"), "应该走逐行块: " + rendered);
        for (int i = 1; i < 14; i++) {
            assertTrue(rendered.contains("值" + i + "内容"),
                    "第 " + i + " 列的值必须完整保留，不能被截断: " + rendered);
        }
    }

    /**
     * 列数不多时仍然画正常的框表，别把降级路径用过头。
     * 同时钉住 snake_case 标识符不被当成 Markdown 强调剥掉下划线——
     * 这个项目里所有工具名都是 snake_case，改写成 readfile 就是指向一个不存在的工具。
     */
    @Test
    void narrowTableStillRendersAsBoxTable() {
        String rendered = TerminalMarkdownRenderer.render("""
                | 名称 | 说明 |
                | --- | --- |
                | read_file | 读取文件内容 |
                | grep_code | 搜索代码 |
                """, 100);
        assertTrue(rendered.contains("read_file"), rendered);
    }
}

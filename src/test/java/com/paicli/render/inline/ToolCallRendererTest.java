package com.paicli.render.inline;

import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolCallRendererTest {

    /**
     * 单组工具调用折叠时用中文标签作标题。
     */
    @Test
    void singleGroupCollapsedHeaderUsesToolLabel() {
        var grouped = ToolCallRenderer.group(List.of(
                tc("read_file", "{\"path\":\"a.md\"}"),
                tc("read_file", "{\"path\":\"b.md\"}")));
        String header = ToolCallRenderer.collapsedHeader(grouped);
        assertTrue(header.contains("⏵"), header);
        assertTrue(header.contains("读取 2 个文件"), header);
        assertTrue(header.contains("ctrl+o"), header);
    }

    /**
     * web_search 折叠标题显示查询词，而不是泛泛的工具名。
     */
    @Test
    void singleWebSearchCollapsedHeaderShowsQuery() {
        var grouped = ToolCallRenderer.group(List.of(
                tc("web_search", "{\"query\":\"Java Agent CLI 架构\"}")));

        String header = ToolCallRenderer.collapsedHeader(grouped);

        assertTrue(header.contains("WebSearch"), header);
        assertTrue(header.contains("Java Agent CLI 架构"), header);
    }

    /**
     * web_fetch 折叠标题显示 URL。
     */
    @Test
    void singleWebFetchCollapsedHeaderShowsUrl() {
        var grouped = ToolCallRenderer.group(List.of(
                tc("web_fetch", "{\"url\":\"https://docs.example.com/about\"}")));

        String header = ToolCallRenderer.collapsedHeader(grouped);

        assertTrue(header.contains("WebFetch"), header);
        assertTrue(header.contains("docs.example.com/about"), header);
    }

    /**
     * 多组时标题显示总次数。
     */
    @Test
    void multipleGroupsCollapsedShowsTotalCount() {
        var grouped = ToolCallRenderer.group(List.of(
                tc("read_file", "{}"),
                tc("write_file", "{}")));
        String header = ToolCallRenderer.collapsedHeader(grouped);
        assertTrue(header.contains("2 组工具调用"), header);
        assertTrue(header.contains("2 次"), header);
    }

    /**
     * 展开后逐行显示工具标签与涉及的路径。
     */
    @Test
    void expandedLinesIncludeToolLabelAndPaths() {
        var grouped = ToolCallRenderer.group(List.of(
                tc("read_file", "{\"path\":\"README.md\"}")));
        List<String> lines = ToolCallRenderer.expandedLines(grouped);
        assertTrue(lines.stream().anyMatch(l -> l.contains("📖 读取 1 个文件")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("README.md")), lines.toString());
    }

    /**
     * 渲染时创建并注册可折叠块，供后续展开/收起。
     */
    @Test
    void rendererCreatesAndRegistersFoldableBlock() {
        // 这条测的是折叠机制本身，不是「该不该折」的策略，所以显式把阈值压到 0 强制折叠。
        // 否则单个工具调用只有一两行，按默认阈值根本不会进折叠路径。
        System.setProperty(FoldPolicy.PROPERTY, "0");
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        BlockRegistry registry = new BlockRegistry();
        ToolCallRenderer r = new ToolCallRenderer(
                new PrintStream(sink, true, StandardCharsets.UTF_8), registry);
        r.render(List.of(tc("read_file", "{\"path\":\"a.md\"}")));
        assertEquals(1, registry.size());
        FoldableBlock b = registry.peekLast();
        assertFalse(b.isExpanded());
        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertTrue(emitted.contains("⏵"), emitted);
    }

    /**
     * 空工具调用列表不产生任何输出。
     */
    @Test
    void emptyToolCallsListIsNoOp() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        BlockRegistry registry = new BlockRegistry();
        ToolCallRenderer r = new ToolCallRenderer(
                new PrintStream(sink, true, StandardCharsets.UTF_8), registry);
        r.render(List.of());
        assertEquals(0, registry.size());
        assertEquals("", sink.toString(StandardCharsets.UTF_8));
    }

    /**
     * 内置工具的标签映射。
     */
    @Test
    void toolLabelRendersBuiltinTools() {
        assertEquals("📖 读取 1 个文件", ToolCallRenderer.toolLabel("read_file", 1));
        assertEquals("✏️ 写入 2 个文件", ToolCallRenderer.toolLabel("write_file", 2));
        assertEquals("⚡ 执行 1 条命令", ToolCallRenderer.toolLabel("execute_command", 1));
    }

    /**
     * MCP 工具的标签映射（带 server 名）。
     */
    @Test
    void toolLabelRendersMcpTool() {
        assertEquals("🔌 调用 MCP 工具 chrome-devtools.click",
                ToolCallRenderer.toolLabel("mcp__chrome-devtools__click", 1));
    }

    /**
     * 从参数里提取关键字段（如 path）用于标题展示。
     */
    @Test
    void extractKeyParamPullsOutPath() {
        assertEquals("README.md",
                ToolCallRenderer.extractKeyParam("read_file", "{\"path\":\"README.md\"}"));
    }

    /**
     * 参数为 null 时返回空串，不抛异常。
     */
    @Test
    void extractKeyParamReturnsEmptyForNullArgs() {
        assertEquals("", ToolCallRenderer.extractKeyParam("read_file", null));
    }

    private static LlmClient.ToolCall tc(String name, String args) {
        return new LlmClient.ToolCall(name + "-id", name, args);
    }

    @org.junit.jupiter.api.AfterEach
    void clearFoldOverride() {
        System.clearProperty(FoldPolicy.PROPERTY);
    }

    /**
     * 默认阈值下，单个工具调用直接铺开，不产生折叠块。
     * 折叠头自己就占一行，压一行内容是负收益。
     */
    @Test
    void shortToolCallIsRenderedInlineWithoutFolding() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        BlockRegistry registry = new BlockRegistry();
        new ToolCallRenderer(new PrintStream(sink, true, StandardCharsets.UTF_8), registry)
                .render(List.of(tc("read_file", "{\"path\":\"a.md\"}")));

        assertEquals(0, registry.size(), "短内容不该注册可折叠块");
        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertFalse(emitted.contains("ctrl+o"), "不该出现展开提示: " + emitted);
        assertTrue(emitted.contains("读取"), "内容要直接可见: " + emitted);
    }

    @Test
    void collapsedHeaderShowsTargetsAndFlattensMultilineCommands() {
        var multiRead = ToolCallRenderer.group(List.of(
                tc("read_file", "{\"path\":\"src/main/Pom.xml\"}"),
                tc("read_file", "{\"path\":\"src/main/App.java\"}")));
        String multiReadHeader = ToolCallRenderer.collapsedHeader(multiRead);
        assertTrue(multiReadHeader.contains("读取 2 个文件"), multiReadHeader);
        assertTrue(multiReadHeader.contains("Pom.xml"), multiReadHeader);
        assertTrue(multiReadHeader.contains("App.java"), multiReadHeader);

        var mixed = ToolCallRenderer.group(List.of(
                tc("execute_command", "{\"command\":\"cd app\\nmvn compile\"}"),
                tc("list_dir", "{\"path\":\".\"}")));
        String mixedHeader = ToolCallRenderer.collapsedHeader(mixed);
        assertFalse(mixedHeader.contains("\n"), "折叠标题不能含换行: " + mixedHeader);
        assertTrue(mixedHeader.contains("Shell(cd app mvn compile)"), mixedHeader);
        assertTrue(mixedHeader.contains("ListDir(.)"), mixedHeader);
    }
}

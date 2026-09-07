package com.paicli.llm;

import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.MessageParam;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖 PaiCLI 消息模型 → Anthropic Messages API 的四处结构性差异。
 * 这些是 OpenAI-compatible 路径上不存在的转换，出错时表现为 400 或"模型悄悄不再并行调用"。
 */
class AnthropicMessageConverterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<ContentBlockParam> blocksOf(MessageParam param) {
        return param.content().blockParams().orElseThrow();
    }

    /**
     * Anthropic 的 system 是顶层字段而不是消息，多条要合并成一段。
     */
    @Test
    void extractsSystemMessagesToTopLevelAndJoinsThem() throws IOException {
        AnthropicMessageConverter.Converted converted = AnthropicMessageConverter.convert(List.of(
                LlmClient.Message.system("你是 PaiCLI。"),
                LlmClient.Message.system("当前项目根是 /tmp/demo。"),
                LlmClient.Message.user("你好")
        ), true);

        assertEquals("你是 PaiCLI。\n\n当前项目根是 /tmp/demo。", converted.system());
        // system 不占 messages 槽位
        assertEquals(1, converted.messages().size());
        assertEquals(MessageParam.Role.USER, converted.messages().get(0).role());
    }

    /**
     * 并行工具产生的多条 tool 结果必须合并进同一条 user 消息。
     * 拆成多条会让模型逐渐放弃并行调用 —— 这是最容易踩且最难察觉的一条。
     */
    @Test
    void mergesParallelToolResultsIntoOneUserMessage() throws IOException {
        // ToolRegistry 默认 4 并发，一轮会产生多条 role="tool"。
        // 必须合并进同一条 user 消息，否则模型会逐渐放弃并行调用。
        AnthropicMessageConverter.Converted converted = AnthropicMessageConverter.convert(List.of(
                LlmClient.Message.user("读这三个文件"),
                LlmClient.Message.assistant(null, List.of(
                        new LlmClient.ToolCall("toolu_1",
                                new LlmClient.ToolCall.Function("read_file", "{\"path\":\"a.java\"}")),
                        new LlmClient.ToolCall("toolu_2",
                                new LlmClient.ToolCall.Function("read_file", "{\"path\":\"b.java\"}")),
                        new LlmClient.ToolCall("toolu_3",
                                new LlmClient.ToolCall.Function("read_file", "{\"path\":\"c.java\"}")))),
                LlmClient.Message.tool("toolu_1", "class A {}"),
                LlmClient.Message.tool("toolu_2", "class B {}"),
                LlmClient.Message.tool("toolu_3", "class C {}")
        ), true);

        // user / assistant / user(合并三条 tool_result) —— 而不是 user/assistant/user/user/user
        assertEquals(3, converted.messages().size());
        assertEquals(MessageParam.Role.USER, converted.messages().get(2).role());

        List<ContentBlockParam> resultBlocks = blocksOf(converted.messages().get(2));
        assertEquals(3, resultBlocks.size());
        assertEquals("toolu_1", resultBlocks.get(0).toolResult().orElseThrow().toolUseId());
        assertEquals("toolu_3", resultBlocks.get(2).toolResult().orElseThrow().toolUseId());
    }

    /**
     * tool_calls 的 arguments 是 JSON 字符串，转成 tool_use 时要变成已解析的对象。
     * 这是 OpenAI 与 Anthropic 协议的结构性差异。
     */
    @Test
    void convertsToolCallArgumentsFromJsonStringToObject() throws IOException {
        AnthropicMessageConverter.Converted converted = AnthropicMessageConverter.convert(List.of(
                LlmClient.Message.user("读文件"),
                LlmClient.Message.assistant("我来读", List.of(
                        new LlmClient.ToolCall("toolu_1", new LlmClient.ToolCall.Function(
                                "read_file", "{\"path\":\"src/Main.java\",\"limit\":50}"))))
        ), true);

        List<ContentBlockParam> blocks = blocksOf(converted.messages().get(1));
        // 文本块 + tool_use 块
        assertEquals(2, blocks.size());
        assertTrue(blocks.get(0).text().isPresent());

        var toolUse = blocks.get(1).toolUse().orElseThrow();
        assertEquals("toolu_1", toolUse.id());
        assertEquals("read_file", toolUse.name());

        // arguments 字符串已经展开成对象的键，而不是塞成一个字符串字段
        var input = toolUse.input()._additionalProperties();
        assertTrue(input.containsKey("path"));
        assertTrue(input.containsKey("limit"));
        assertTrue(String.valueOf(input.get("path")).contains("src/Main.java"));
    }

    /**
     * 参数 JSON 非法时降级成空输入，而不是让整轮请求失败。
     */
    @Test
    void degradesMalformedToolArgumentsToEmptyInput() throws IOException {
        AnthropicMessageConverter.Converted converted = AnthropicMessageConverter.convert(List.of(
                LlmClient.Message.user("读文件"),
                LlmClient.Message.assistant(null, List.of(
                        new LlmClient.ToolCall("toolu_1",
                                new LlmClient.ToolCall.Function("read_file", "{不是合法 JSON"))))
        ), true);

        var toolUse = blocksOf(converted.messages().get(1)).get(0).toolUse().orElseThrow();
        // 不抛异常整轮失败，退化成空参数，让工具层报"参数缺失"
        assertTrue(toolUse.input()._additionalProperties().isEmpty());
    }

    /**
     * 历史第一条不能是 assistant，直接拒绝。
     * Anthropic 要求消息从 user 开始。
     */
    @Test
    void rejectsHistoryWhoseFirstMessageIsAssistant() {
        IOException error = assertThrows(IOException.class, () -> AnthropicMessageConverter.convert(List.of(
                LlmClient.Message.assistant("我先说话")
        ), true));
        assertTrue(error.getMessage().contains("首条消息为 user"));
    }

    /**
     * 空的工具结果用占位符替代。
     * Anthropic 不接受空的 tool_result block。
     */
    @Test
    void substitutesPlaceholderForEmptyToolResult() throws IOException {
        AnthropicMessageConverter.Converted converted = AnthropicMessageConverter.convert(List.of(
                LlmClient.Message.user("跑一下"),
                LlmClient.Message.assistant(null, List.of(new LlmClient.ToolCall(
                        "toolu_1", new LlmClient.ToolCall.Function("execute_command", "{}")))),
                LlmClient.Message.tool("toolu_1", "")
        ), true);

        var toolResult = blocksOf(converted.messages().get(2)).get(0).toolResult().orElseThrow();
        String content = toolResult.content().orElseThrow().string().orElseThrow();
        // Anthropic 会拒绝内容为空的 tool_result
        assertFalse(content.isBlank());
    }

    /**
     * 工具定义要摊平成 Anthropic 的 input_schema 结构。
     */
    @Test
    void flattensToolSchemaIntoInputSchema() throws Exception {
        var parameters = MAPPER.readTree("""
                {
                  "type": "object",
                  "properties": {
                    "path": {"type": "string", "description": "文件路径"},
                    "limit": {"type": "integer"}
                  },
                  "required": ["path"]
                }
                """);

        var tools = AnthropicMessageConverter.convertTools(List.of(
                new LlmClient.Tool("read_file", "读取文件", parameters)));

        assertEquals(1, tools.size());
        var tool = tools.get(0);
        assertEquals("read_file", tool.name());
        assertEquals("读取文件", tool.description().orElseThrow());
        // OpenAI 那边包在 function.parameters 里，Anthropic 是平铺的 input_schema
        assertEquals(List.of("path"), tool.inputSchema().required().orElseThrow());
        assertTrue(tool.inputSchema().properties().orElseThrow()
                ._additionalProperties().containsKey("path"));
    }

    /**
     * provider 不支持图片时剥离 image block。
     */
    @Test
    void stripsImagesWhenProviderDoesNotSupportThem() throws IOException {
        LlmClient.Message withImage = LlmClient.Message.user(List.of(
                LlmClient.ContentPart.text("看这张图"),
                LlmClient.ContentPart.imageBase64("AAAA", "image/png")));

        var converted = AnthropicMessageConverter.convert(List.of(withImage), false);
        List<ContentBlockParam> blocks = blocksOf(converted.messages().get(0));
        assertTrue(blocks.stream().allMatch(b -> b.image().isEmpty()));
    }

    /**
     * 支持图片时转成 Anthropic 的 base64 source 格式。
     */
    @Test
    void keepsImagesAsAnthropicBase64SourceWhenSupported() throws IOException {
        LlmClient.Message withImage = LlmClient.Message.user(List.of(
                LlmClient.ContentPart.text("看这张图"),
                LlmClient.ContentPart.imageBase64("AAAA", "image/png")));

        var converted = AnthropicMessageConverter.convert(List.of(withImage), true);
        List<ContentBlockParam> blocks = blocksOf(converted.messages().get(0));
        var image = blocks.stream().filter(b -> b.image().isPresent()).findFirst().orElseThrow();
        // Anthropic 用 source.base64，不是 OpenAI 的 image_url
        assertTrue(image.image().orElseThrow().source().base64().isPresent());
    }
}

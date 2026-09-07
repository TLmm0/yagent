package com.paicli.llm;

import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.Base64ImageSource;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.anthropic.models.messages.UrlImageSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * PaiCLI 统一消息模型（{@link LlmClient.Message}）→ Anthropic Messages API 的转换层。
 *
 * Anthropic 不是 OpenAI-compatible，四处结构性差异都在这里收敛：
 *
 * 1. system 不是消息角色，要提到顶层 system 字段；多条 system 消息按顺序拼接。
 * 2. assistant 的 tool_calls 变成 content 里的 tool_use block，且 arguments 从
 *    JSON **字符串** 变成已解析的 **对象**。
 * 3. role="tool" 的工具结果没有对应角色，要变成 **user** 消息里的 tool_result block。
 * 4. 消息角色必须 user/assistant 交替，所以转换后要合并相邻同角色消息 ——
 *    这条对 PaiCLI 尤其关键：ToolRegistry 默认 4 并发，一轮会产生多条 role="tool"
 *    消息，**必须合并进同一条 user 消息**。拆成多条不会报错，但会让模型逐渐放弃并行调用。
 *
 * 图片块形状也不同：OpenAI 用 image_url，Anthropic 用 source.type=base64/url。
 */
final class AnthropicMessageConverter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 工具结果为空时的占位符：Anthropic 会拒绝内容为空的 tool_result block。 */
    private static final String EMPTY_TOOL_RESULT = "(工具无输出)";

    private AnthropicMessageConverter() {
    }

    /** 转换结果：顶层 system 提示词 + 交替角色的消息列表。 */
    record Converted(String system, List<MessageParam> messages) {
    }

    static Converted convert(List<LlmClient.Message> messages, boolean supportsImageInput) throws IOException {
        StringBuilder system = new StringBuilder();
        List<Pending> pending = new ArrayList<>();

        if (messages != null) {
            for (LlmClient.Message msg : messages) {
                if (msg == null) {
                    continue;
                }
                String role = msg.role() == null ? "user" : msg.role();
                switch (role) {
                    case "system" -> appendSystem(system, msg);
                    case "tool" -> push(pending, MessageParam.Role.USER, List.of(toolResultBlock(msg)));
                    case "assistant" -> push(pending, MessageParam.Role.ASSISTANT, assistantBlocks(msg));
                    default -> push(pending, MessageParam.Role.USER, userBlocks(msg, supportsImageInput));
                }
            }
        }

        if (pending.isEmpty()) {
            throw new IOException("转换后没有任何 user/assistant 消息，Anthropic Messages API 要求 messages 非空");
        }
        if (pending.get(0).role != MessageParam.Role.USER) {
            throw new IOException("Anthropic Messages API 要求首条消息为 user，当前首条是 assistant；"
                    + "请检查调用方传入的会话历史");
        }

        List<MessageParam> result = new ArrayList<>(pending.size());
        for (Pending p : pending) {
            result.add(MessageParam.builder()
                    .role(p.role)
                    .contentOfBlockParams(p.blocks)
                    .build());
        }
        return new Converted(system.toString().trim(), result);
    }

    /**
     * PaiCLI 的 Tool（name + description + JsonNode parameters）→ Anthropic Tool。
     * OpenAI 那边要包一层 {"type":"function","function":{...,"parameters":...}}，
     * Anthropic 是平铺的 {name, description, input_schema}。
     */
    static List<Tool> convertTools(List<LlmClient.Tool> tools) {
        List<Tool> converted = new ArrayList<>();
        if (tools == null) {
            return converted;
        }
        for (LlmClient.Tool tool : tools) {
            if (tool == null || tool.name() == null || tool.name().isBlank()) {
                continue;
            }
            Tool.InputSchema.Builder schema = Tool.InputSchema.builder();
            JsonNode parameters = tool.parameters();
            if (parameters != null) {
                JsonNode properties = parameters.path("properties");
                if (properties.isObject() && !properties.isEmpty()) {
                    Tool.InputSchema.Properties.Builder props = Tool.InputSchema.Properties.builder();
                    Iterator<Map.Entry<String, JsonNode>> fields = properties.fields();
                    while (fields.hasNext()) {
                        Map.Entry<String, JsonNode> field = fields.next();
                        props.putAdditionalProperty(field.getKey(), JsonValue.from(toPlainObject(field.getValue())));
                    }
                    schema.properties(props.build());
                }
                JsonNode required = parameters.path("required");
                if (required.isArray() && !required.isEmpty()) {
                    List<String> names = new ArrayList<>();
                    for (JsonNode node : required) {
                        String name = node.asText("");
                        if (!name.isBlank()) {
                            names.add(name);
                        }
                    }
                    if (!names.isEmpty()) {
                        schema.required(names);
                    }
                }
            }

            Tool.Builder builder = Tool.builder()
                    .name(tool.name())
                    .inputSchema(schema.build());
            if (tool.description() != null && !tool.description().isBlank()) {
                builder.description(tool.description());
            }
            converted.add(builder.build());
        }
        return converted;
    }

    // === 内部实现 ===

    private static void appendSystem(StringBuilder system, LlmClient.Message msg) {
        String text = msg.content();
        if (text == null || text.isBlank()) {
            return;
        }
        if (!system.isEmpty()) {
            system.append("\n\n");
        }
        system.append(text);
    }

    private static ContentBlockParam toolResultBlock(LlmClient.Message msg) {
        String content = msg.content() == null || msg.content().isBlank()
                ? EMPTY_TOOL_RESULT
                : msg.content();
        ToolResultBlockParam.Builder builder = ToolResultBlockParam.builder().content(content);
        if (msg.toolCallId() != null && !msg.toolCallId().isBlank()) {
            builder.toolUseId(msg.toolCallId());
        }
        return ContentBlockParam.ofToolResult(builder.build());
    }

    private static List<ContentBlockParam> assistantBlocks(LlmClient.Message msg) {
        List<ContentBlockParam> blocks = new ArrayList<>();
        if (msg.content() != null && !msg.content().isBlank()) {
            blocks.add(ContentBlockParam.ofText(TextBlockParam.builder().text(msg.content()).build()));
        }
        if (msg.toolCalls() != null) {
            for (LlmClient.ToolCall call : msg.toolCalls()) {
                if (call == null || call.function() == null) {
                    continue;
                }
                ToolUseBlockParam.Input.Builder input = ToolUseBlockParam.Input.builder();
                JsonNode parsed = parseArguments(call.function().arguments());
                Iterator<Map.Entry<String, JsonNode>> fields = parsed.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    input.putAdditionalProperty(field.getKey(), JsonValue.from(toPlainObject(field.getValue())));
                }
                blocks.add(ContentBlockParam.ofToolUse(ToolUseBlockParam.builder()
                        .id(call.id())
                        .name(call.function().name())
                        .input(input.build())
                        .build()));
            }
        }
        return blocks;
    }

    private static List<ContentBlockParam> userBlocks(LlmClient.Message msg, boolean supportsImageInput) {
        LlmClient.Message effective = msg;
        if (msg.hasImageContent() && !supportsImageInput) {
            effective = msg.withoutImageContent(
                    "当前 provider/model 不支持图片附件，已省略 {count} 张；请基于文字工具结果继续。");
        }

        List<ContentBlockParam> blocks = new ArrayList<>();
        if (!effective.hasContentParts()) {
            if (effective.content() != null && !effective.content().isBlank()) {
                blocks.add(ContentBlockParam.ofText(TextBlockParam.builder().text(effective.content()).build()));
            }
            return blocks;
        }

        for (LlmClient.ContentPart part : effective.contentParts()) {
            if (part == null) {
                continue;
            }
            if (part.isText()) {
                if (part.text() != null && !part.text().isBlank()) {
                    blocks.add(ContentBlockParam.ofText(TextBlockParam.builder().text(part.text()).build()));
                }
                continue;
            }
            if (part.isImage()) {
                ContentBlockParam imageBlock = imageBlock(part);
                if (imageBlock != null) {
                    blocks.add(imageBlock);
                }
            }
        }

        if (blocks.isEmpty() && effective.content() != null && !effective.content().isBlank()) {
            blocks.add(ContentBlockParam.ofText(TextBlockParam.builder().text(effective.content()).build()));
        }
        return blocks;
    }

    private static ContentBlockParam imageBlock(LlmClient.ContentPart part) {
        if ("image_url".equals(part.type())) {
            if (part.imageUrl() == null || part.imageUrl().isBlank()) {
                return null;
            }
            return ContentBlockParam.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofUrl(
                            UrlImageSource.builder().url(part.imageUrl()).build()))
                    .build());
        }
        if ("image_base64".equals(part.type())) {
            if (part.imageBase64() == null || part.imageBase64().isBlank()) {
                return null;
            }
            String mimeType = part.mimeType() == null || part.mimeType().isBlank() ? "image/png" : part.mimeType();
            return ContentBlockParam.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofBase64(Base64ImageSource.builder()
                            .data(part.imageBase64())
                            .mediaType(Base64ImageSource.MediaType.of(mimeType))
                            .build()))
                    .build());
        }
        return null;
    }

    /**
     * 追加消息块，并把相邻同角色的块合并进同一条消息。
     * 并行工具结果依赖这里合并——见类注释第 4 条。
     */
    private static void push(List<Pending> pending, MessageParam.Role role, List<ContentBlockParam> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return;
        }
        if (!pending.isEmpty() && pending.get(pending.size() - 1).role == role) {
            pending.get(pending.size() - 1).blocks.addAll(blocks);
            return;
        }
        Pending next = new Pending(role);
        next.blocks.addAll(blocks);
        pending.add(next);
    }

    private static JsonNode parseArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(arguments);
            return parsed != null && parsed.isObject() ? parsed : MAPPER.createObjectNode();
        } catch (Exception e) {
            // 模型偶尔会吐出不合法 JSON；这里退化成空参数，让工具层报"参数缺失"而不是整轮失败。
            return MAPPER.createObjectNode();
        }
    }

    private static Object toPlainObject(JsonNode node) {
        return MAPPER.convertValue(node, Object.class);
    }

    private static final class Pending {
        private final MessageParam.Role role;
        private final List<ContentBlockParam> blocks = new ArrayList<>();

        private Pending(MessageParam.Role role) {
            this.role = role;
        }
    }
}

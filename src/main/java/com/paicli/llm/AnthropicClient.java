package com.paicli.llm;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RawContentBlockDelta;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.ToolUseBlock;
import com.anthropic.models.messages.Usage;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Anthropic Claude provider（Messages API）。
 *
 * 这是 PaiCLI 第一个非 OpenAI-compatible 的 provider，所以不继承
 * {@link AbstractOpenAiCompatibleClient}，而是直接实现 {@link LlmClient}：
 * 请求体、消息角色、工具调用形状、流式事件全都不同，抽象共用只会互相迁就。
 * 消息层的四处结构性差异集中在 {@link AnthropicMessageConverter}。
 *
 * 可调系统属性：
 * <ul>
 *   <li>{@code paicli.anthropic.max.tokens} —— 单次响应上限（必填参数，默认 32000）</li>
 *   <li>{@code paicli.anthropic.effort} —— low/medium/high/xhigh/max，不设则用 API 默认（high）</li>
 *   <li>{@code paicli.anthropic.thinking} —— 设为 off 关闭 adaptive thinking</li>
 * </ul>
 *
 * 已知边界：PaiCLI 的 {@code Message.reasoningContent} 只存纯文本摘要，无法还原带签名的
 * thinking block，因此历史回灌时不发送 thinking block（只发文本与 tool_use）。这与
 * DeepSeek/Kimi 必须回灌 {@code reasoning_content} 的规则不同，不要互相套用。
 */
public class AnthropicClient implements LlmClient {

    private static final String DEFAULT_MODEL = "claude-opus-5";
    private static final long DEFAULT_MAX_TOKENS = 32_000L;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final com.anthropic.client.AnthropicClient client;
    private final String model;

    public AnthropicClient(String apiKey, String model, String baseUrl) {
        this.model = model != null && !model.isBlank() ? model.trim() : DEFAULT_MODEL;
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder().apiKey(apiKey);
        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl.trim());
        }
        this.client = builder.build();
    }

    @Override
    public ChatResponse chat(List<LlmClient.Message> messages, List<LlmClient.Tool> tools) throws IOException {
        return chat(messages, tools, StreamListener.NO_OP);
    }

    @Override
    public ChatResponse chat(List<LlmClient.Message> messages,
                             List<LlmClient.Tool> tools,
                             StreamListener listener) throws IOException {
        StreamListener streamListener = listener == null ? StreamListener.NO_OP : listener;
        AnthropicMessageConverter.Converted converted =
                AnthropicMessageConverter.convert(messages, supportsImageInput());

        MessageCreateParams.Builder params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(maxTokens())
                .messages(converted.messages());

        if (!converted.system().isBlank()) {
            params.system(converted.system());
        }
        // 顶层自动缓存：PaiCLI 的 system prompt 大且稳定，命中后按 ~0.1x 计价。
        params.cacheControl(com.anthropic.models.messages.CacheControlEphemeral.builder().build());

        if (thinkingEnabled()) {
            // display=summarized：PaiCLI 的 inline renderer 要把 reasoning 流式显示给用户，
            // 默认的 omitted 会让 thinking 块文本为空，表现为"长时间没有输出"。
            params.thinking(ThinkingConfigAdaptive.builder()
                    .display(ThinkingConfigAdaptive.Display.SUMMARIZED)
                    .build());
        }

        OutputConfig.Effort effort = configuredEffort();
        if (effort != null) {
            params.outputConfig(OutputConfig.builder().effort(effort).build());
        }

        // 注意：本类 implements LlmClient，继承的嵌套类型 LlmClient.Tool / LlmClient.Message
        // 会遮蔽同名 import，所以 SDK 的 Tool / Message 必须全限定。
        List<com.anthropic.models.messages.Tool> convertedTools =
                AnthropicMessageConverter.convertTools(tools);
        for (com.anthropic.models.messages.Tool tool : convertedTools) {
            params.addTool(tool);
        }

        MessageAccumulator accumulator = MessageAccumulator.create();
        try (StreamResponse<RawMessageStreamEvent> stream = client.messages().createStreaming(params.build())) {
            for (RawMessageStreamEvent event : (Iterable<RawMessageStreamEvent>) stream.stream()::iterator) {
                accumulator.accumulate(event);
                event.contentBlockDelta().ifPresent(deltaEvent -> {
                    RawContentBlockDelta delta = deltaEvent.delta();
                    delta.text().ifPresent(text -> {
                        if (!text.text().isEmpty()) {
                            streamListener.onContentDelta(text.text());
                        }
                    });
                    delta.thinking().ifPresent(thinking -> {
                        if (!thinking.thinking().isEmpty()) {
                            streamListener.onReasoningDelta(thinking.thinking());
                        }
                    });
                });
            }
        } catch (RuntimeException e) {
            throw new IOException("Anthropic API 请求失败: " + e.getMessage(), e);
        }

        return toChatResponse(accumulator.message());
    }

    private ChatResponse toChatResponse(com.anthropic.models.messages.Message message) throws IOException {
        // refusal 是 HTTP 200 + 空/半截 content，无脑读 content[0] 会崩，必须先判断。
        if (message.stopReason().filter(StopReason.REFUSAL::equals).isPresent()) {
            throw new IOException("Claude 安全策略拒绝了本次请求（stop_reason=refusal）。"
                    + "可尝试换用其他 provider，或调整提问方式。");
        }

        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        List<ToolCall> toolCalls = new ArrayList<>();

        for (ContentBlock block : message.content()) {
            block.text().ifPresent(text -> content.append(text.text()));
            block.thinking().ifPresent(thinking -> reasoning.append(thinking.thinking()));
            block.toolUse().ifPresent(toolUse -> toolCalls.add(toToolCall(toolUse)));
        }

        Usage usage = message.usage();
        int cachedInputTokens = usage.cacheReadInputTokens().orElse(0L).intValue();

        if (content.isEmpty() && reasoning.isEmpty() && toolCalls.isEmpty()) {
            throw new IOException("Anthropic API 返回空内容，请检查 model 配置是否正确（当前: " + model + "）");
        }

        return new ChatResponse(
                "assistant",
                content.toString(),
                reasoning.toString(),
                toolCalls.isEmpty() ? null : toolCalls,
                (int) usage.inputTokens(),
                (int) usage.outputTokens(),
                cachedInputTokens
        );
    }

    /** tool_use.input 是 JSON 对象；PaiCLI 的 ToolCall.arguments 是 JSON 字符串，这里要序列化回去。 */
    private ToolCall toToolCall(ToolUseBlock toolUse) {
        String arguments;
        try {
            arguments = MAPPER.writeValueAsString(toolUse._input());
        } catch (Exception e) {
            arguments = "{}";
        }
        return new ToolCall(toolUse.id(), new ToolCall.Function(toolUse.name(), arguments));
    }

    @Override
    public String getModelName() {
        return model;
    }

    @Override
    public String getProviderName() {
        return "anthropic";
    }

    @Override
    public int maxContextWindow() {
        String normalized = model.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("claude-haiku")) {
            return 200_000;
        }
        if (normalized.startsWith("claude-opus")
                || normalized.startsWith("claude-sonnet-5")
                || normalized.startsWith("claude-sonnet-4-6")
                || normalized.startsWith("claude-fable")
                || normalized.startsWith("claude-mythos")) {
            return 1_000_000;
        }
        return 200_000;
    }

    @Override
    public boolean supportsPromptCaching() {
        return true;
    }

    @Override
    public String promptCacheMode() {
        return "explicit";
    }

    @Override
    public boolean supportsImageInput() {
        return true;
    }

    private long maxTokens() {
        String raw = System.getProperty("paicli.anthropic.max.tokens");
        if (raw != null && !raw.isBlank()) {
            try {
                long parsed = Long.parseLong(raw.trim());
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 落回默认值
            }
        }
        return DEFAULT_MAX_TOKENS;
    }

    private boolean thinkingEnabled() {
        String raw = System.getProperty("paicli.anthropic.thinking");
        return raw == null || !"off".equalsIgnoreCase(raw.trim());
    }

    private OutputConfig.Effort configuredEffort() {
        String raw = System.getProperty("paicli.anthropic.effort");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "low" -> OutputConfig.Effort.LOW;
            case "medium" -> OutputConfig.Effort.MEDIUM;
            case "high" -> OutputConfig.Effort.HIGH;
            case "xhigh" -> OutputConfig.Effort.XHIGH;
            case "max" -> OutputConfig.Effort.MAX;
            default -> null;
        };
    }
}

package com.paicli.eval.harness;

import com.paicli.llm.LlmClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 包一层真实客户端，记下调用次数、token 和每次请求的最后一条消息。会被并发调用（分段摘要是并发发的）。
 */
public final class CountingLlmClient implements LlmClient {

    private final LlmClient delegate;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicLong inputTokens = new AtomicLong();
    private final AtomicLong outputTokens = new AtomicLong();
    private final AtomicLong cachedInputTokens = new AtomicLong();
    private final AtomicLong requestChars = new AtomicLong();
    private final List<String> prompts = Collections.synchronizedList(new ArrayList<>());

    public CountingLlmClient(LlmClient delegate) {
        this.delegate = delegate;
    }

    @Override
    public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
        record(messages);
        return count(delegate.chat(messages, tools));
    }

    @Override
    public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
        record(messages);
        return count(delegate.chat(messages, tools, listener));
    }

    private void record(List<Message> messages) {
        calls.incrementAndGet();
        prompts.add(messages.isEmpty() ? "" : String.valueOf(messages.get(messages.size() - 1).content()));
        long chars = 0;
        for (Message m : messages) {
            chars += m.content() == null ? 0 : m.content().length();
            if (m.toolCalls() != null) {
                for (ToolCall call : m.toolCalls()) {
                    chars += call.arguments() == null ? 0 : call.arguments().length();
                }
            }
        }
        requestChars.addAndGet(chars);
    }

    private ChatResponse count(ChatResponse response) {
        if (response != null) {
            inputTokens.addAndGet(response.inputTokens());
            outputTokens.addAndGet(response.outputTokens());
            cachedInputTokens.addAndGet(response.cachedInputTokens());
        }
        return response;
    }

    public int calls() {
        return calls.get();
    }

    public long inputTokens() {
        return inputTokens.get();
    }

    public long outputTokens() {
        return outputTokens.get();
    }

    /** 输入里命中提示词缓存的那部分（provider 不报就是 0）。 */
    public long cachedInputTokens() {
        return cachedInputTokens.get();
    }

    /** 发出去的消息正文总字符数（含工具调用参数），用来看各方式实际发了多少。 */
    public long requestChars() {
        return requestChars.get();
    }

    public List<String> prompts() {
        synchronized (prompts) {
            return List.copyOf(prompts);
        }
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    @Override
    public String getProviderName() {
        return delegate.getProviderName();
    }

    @Override
    public int maxContextWindow() {
        return delegate.maxContextWindow();
    }

    @Override
    public boolean supportsPromptCaching() {
        return delegate.supportsPromptCaching();
    }

    @Override
    public boolean supportsTools() {
        return delegate.supportsTools();
    }

    @Override
    public boolean supportsImageInput() {
        return delegate.supportsImageInput();
    }

    @Override
    public String promptCacheMode() {
        return delegate.promptCacheMode();
    }
}

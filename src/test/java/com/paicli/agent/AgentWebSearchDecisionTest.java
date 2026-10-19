package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.tool.ExpandedInput;
import com.paicli.tool.SubmittedInput;
import com.paicli.tool.ToolOutput;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentWebSearchDecisionTest {

    private static final String BARE_ARTICLE_TITLE =
            "阿里员工：作为一名合格的375员工，老板在的时候9点走，老板不在的时候6点半走，老板9点前走了那就跟着走（附Agent面试题）";
    private static final String HALLUCINATED_WECHAT_URL =
            "https://mp.weixin.qq.com/s/X1kQ_5tHZgO-zJfQrN1z2g";

    /**
     * 模型没主动调用前不擅自发起联网搜索。
     * 联网是有代价且有隐私影响的动作，不能由框架替模型决定。
     */
    @Test
    void doesNotRunWebSearchBeforeModelToolCallForCurrentReadme(@TempDir Path tempDir) {
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "已读取 README。", null, 20, 5)
        ));
        RecordingToolRegistry registry = new RecordingToolRegistry();
        registry.setProjectPath(tempDir.toString());
        Agent agent = new Agent(llm, registry);

        agent.run("读一下当前的readme");

        assertEquals(0, registry.webSearchCalls);
    }

    /**
     * 用户只给了标题时，模型编出来的 web_fetch 被拦截。
     */
    @Test
    void blocksHallucinatedWebFetchWhenUserOnlyProvidesBareTitle(@TempDir Path tempDir) {
        LlmClient.ToolCall hallucinatedFetch = toolCall(
                "call_fetch",
                "web_fetch",
                "{\"url\":\"" + HALLUCINATED_WECHAT_URL + "\",\"max_chars\":15000}");
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse(
                        "assistant",
                        "",
                        "用户想让我访问一个链接并获取内容。",
                        List.of(hallucinatedFetch),
                        20,
                        5),
                new LlmClient.ChatResponse(
                        "assistant",
                        "你只发了一个标题。你希望我改标题、分析内容，还是帮你搜索原文？",
                        null,
                        20,
                        5)
        ));
        RecordingToolRegistry registry = new RecordingToolRegistry();
        registry.setProjectPath(tempDir.toString());
        Agent agent = new Agent(llm, registry);

        agent.run(BARE_ARTICLE_TITLE);

        assertEquals(0, registry.executedInvocations.size(),
                "裸标题不能把模型臆造的 URL 交给底层 ToolRegistry 执行");
        assertEquals(2, llm.messageSnapshots.size());
        assertNotNull(llm.toolSnapshots.get(0));
        assertTrue(llm.toolSnapshots.get(0).stream().anyMatch(tool -> tool.name().equals("web_search")),
                "工具不按原文猜意图隐藏，裸标题这一轮也看得见联网工具");
        assertTrue(llm.messageSnapshots.get(1).stream()
                        .filter(message -> "tool".equals(message.role()))
                        .map(LlmClient.Message::content)
                        .anyMatch(content -> content != null && content.contains("UNGROUNDED_URL")),
                "臆造的 URL 在调用时被拒，并以稳定 UNGROUNDED_URL code 回灌模型");
    }

    /**
     * @ 引用展开后的内容不能为 URL 授信。
     * 展开内容来自文件或 MCP 资源，不等于用户的指令。
     */
    @Test
    void expandedMentionContentCannotGrantToolsOrGroundUrls(@TempDir Path tempDir) {
        LlmClient.ToolCall hallucinatedFetch = toolCall(
                "call_fetch",
                "web_fetch",
                "{\"url\":\"https://example.com/from-expanded-file\"}");
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse(
                        "assistant", "", "展开内容里有 URL。", List.of(hallucinatedFetch), 20, 5),
                new LlmClient.ChatResponse(
                        "assistant", "你希望我如何处理这个标题？", null, 20, 5)
        ));
        RecordingToolRegistry registry = new RecordingToolRegistry();
        registry.setProjectPath(tempDir.toString());
        Agent agent = new Agent(llm, registry);
        String expandedInput = BARE_ARTICLE_TITLE
                + "\n<file path=\"README.md\">问题？ https://example.com/from-expanded-file</file>";

        // 类型区分让这个用例的意图一眼可见：URL 只存在于展开内容里，提交原文里没有
        agent.run(ExpandedInput.of(expandedInput), SubmittedInput.of(BARE_ARTICLE_TITLE));

        assertEquals(0, registry.executedInvocations.size());
        assertTrue(llm.messageSnapshots.get(1).stream()
                .filter(message -> "tool".equals(message.role()))
                .map(LlmClient.Message::content)
                .anyMatch(content -> content != null && content.contains("UNGROUNDED_URL")));
    }

    /**
     * 用户明确要求搜索时放行。
     */
    @Test
    void allowsWebSearchWhenUserExplicitlyRequestsIt(@TempDir Path tempDir) {
        LlmClient.ToolCall webSearch = toolCall(
                "call_search",
                "web_search",
                "{\"query\":\"阿里员工 375 员工 Agent 面试题\",\"top_k\":5}");
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse(
                        "assistant",
                        "",
                        "用户明确要求搜索原文。",
                        List.of(webSearch),
                        20,
                        5),
                new LlmClient.ChatResponse(
                        "assistant",
                        "我找到了相关搜索结果。",
                        null,
                        20,
                        5)
        ));
        RecordingToolRegistry registry = new RecordingToolRegistry();
        registry.stubWebSearchResult = "1. 阿里员工 375 员工（https://example.com/article）";
        registry.setProjectPath(tempDir.toString());
        Agent agent = new Agent(llm, registry);

        agent.run("帮我搜索这个标题的原文：" + BARE_ARTICLE_TITLE);

        assertEquals(1, registry.executedInvocations.size());
        assertEquals("web_search", registry.executedInvocations.get(0).name());
        assertTrue(llm.toolSnapshots.get(0).stream()
                .anyMatch(tool -> "web_search".equals(tool.name())));
        assertTrue(llm.messageSnapshots.get(1).stream()
                        .filter(message -> "tool".equals(message.role()))
                        .map(LlmClient.Message::content)
                        .anyMatch(content -> content != null
                                && content.startsWith("<untrusted_content source=\"web_search\">")
                                && content.contains(registry.stubWebSearchResult)),
                "允许的搜索结果应回灌给下一轮模型，并包在外部内容边界里");
    }

    private static LlmClient.ToolCall toolCall(String id, String name, String arguments) {
        return new LlmClient.ToolCall(id, name, arguments);
    }

    private static final class RecordingToolRegistry extends ToolRegistry {
        private int webSearchCalls;
        private final List<ToolInvocation> executedInvocations = new ArrayList<>();
        private String stubWebSearchResult;

        @Override
        public ToolOutput executeToolOutput(String name, String argumentsJson) {
            if ("web_search".equals(name)) {
                webSearchCalls++;
            }
            return super.executeToolOutput(name, argumentsJson);
        }

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations,
                                                      java.util.function.Consumer<ToolExecutionResult> onFinished) {
            executedInvocations.addAll(invocations);
            if (stubWebSearchResult != null
                    && invocations.size() == 1
                    && "web_search".equals(invocations.get(0).name())) {
                ToolInvocation invocation = invocations.get(0);
                return List.of(new ToolExecutionResult(
                        invocation.id(),
                        invocation.name(),
                        invocation.argumentsJson(),
                        stubWebSearchResult,
                        0,
                        false,
                        List.of()));
            }
            return super.executeTools(invocations, onFinished);
        }
    }

    private static final class RecordingClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Message>> messageSnapshots = new ArrayList<>();
        private final List<List<Tool>> toolSnapshots = new ArrayList<>();

        private RecordingClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            messageSnapshots.add(List.copyOf(messages));
            toolSnapshots.add(tools == null ? null : List.copyOf(tools));
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
        }

        @Override
        public String getModelName() {
            return "test";
        }

        @Override
        public String getProviderName() {
            return "test";
        }
    }
}

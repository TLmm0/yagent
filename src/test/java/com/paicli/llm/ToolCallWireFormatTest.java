package com.paicli.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LlmClient.ToolCall} 内存里是平的三个字段，线上格式的差异全部留在序列化层。
 *
 * <p>拍平之前，OpenAI 那层 {@code function} 嵌套由 record 的结构保证；拍平之后只剩
 * {@code AbstractOpenAiCompatibleClient} 里手写的几行 {@code putObject}。这组测试就是
 * 补上那层保证——嵌套一旦掉了，所有 OpenAI 兼容 provider 都会静默失败（上游收不到工具调用，
 * 不报错，只是当没发生过）。
 *
 * <p>Anthropic 那一侧的 tool_use 转换由 {@code AnthropicMessageConverterTest} 覆盖。
 */
class ToolCallWireFormatTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static MockResponse doneStream() {
        return new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""
                        data: {"choices":[{"delta":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}

                        data: [DONE]

                        """);
    }

    /**
     * 出站：平的 record 必须重新套回 OpenAI 的 {@code {id, type, function:{name, arguments}}}。
     */
    @Test
    void flatToolCallSerializesBackIntoNestedOpenAiShape() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(doneStream());
            KimiClient client = new KimiClient("test-key", "kimi-k2.6", server.url("/v1").toString());

            client.chat(List.of(LlmClient.Message.assistant(
                    null, "",
                    List.of(new LlmClient.ToolCall("call_1", "read_file", "{\"path\":\"README.md\"}")))), null);

            JsonNode tc = MAPPER.readTree(server.takeRequest().getBody().readUtf8())
                    .path("messages").get(0).path("tool_calls").get(0);

            assertEquals("call_1", tc.path("id").asText());
            assertEquals("function", tc.path("type").asText());
            assertTrue(tc.path("function").isObject(), "function 必须是嵌套对象，不能被拍平发出去");
            assertEquals("read_file", tc.path("function").path("name").asText());
            // arguments 是 JSON 字符串，不是对象
            assertTrue(tc.path("function").path("arguments").isTextual(),
                    "arguments 必须以字符串形式发出，不能是解析后的对象");
            assertEquals("{\"path\":\"README.md\"}", tc.path("function").path("arguments").asText());
        }
    }

    /**
     * 入站：分片的 name 与 arguments 按 index 攒回平的 record，并行调用不串台。
     */
    @Test
    void fragmentedStreamDeltasAccumulateIntoFlatToolCalls() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("""
                            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"read_","arguments":""}}]}}]}

                            data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"list_dir","arguments":"{\\"path\\":"}}]}}]}

                            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"file","arguments":"{\\"path\\":\\"a.java\\"}"}}]}}]}

                            data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\\".\\"}"}}]}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}

                            data: [DONE]

                            """));
            KimiClient client = new KimiClient("test-key", "kimi-k2.6", server.url("/v1").toString());

            List<LlmClient.ToolCall> calls =
                    client.chat(List.of(LlmClient.Message.user("go")), null).toolCalls();

            assertNotNull(calls, "分片攒完应当产出工具调用");
            assertEquals(2, calls.size());
            // 函数名本身也是分片到达的
            assertEquals("call_a", calls.get(0).id());
            assertEquals("read_file", calls.get(0).name());
            assertEquals("{\"path\":\"a.java\"}", calls.get(0).arguments());
            // 交错到达的第二个调用按 index 归位，不被第一个污染
            assertEquals("call_b", calls.get(1).id());
            assertEquals("list_dir", calls.get(1).name());
            assertEquals("{\"path\":\".\"}", calls.get(1).arguments());
        }
    }
}

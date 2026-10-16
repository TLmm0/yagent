package com.paicli.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.config.PaiCliConfig;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GLM 思考级别（thinking.type 开关 + reasoning_effort 强度）端到端的线格式验证：
 * 配置落盘 → 工厂构造 → 请求体注入，以及用户显式切换时才发送这些字段。
 */
class GlmThinkingLevelTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static MockResponse doneStream() {
        return new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("""
                        data: {"choices":[{"delta":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}

                        data: [DONE]

                        """);
    }

    private static JsonNode sentBody(String model, String thinkingLevel) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(doneStream());
            GLMClient client = new GLMClient("k", model, server.url("/v1").toString(), thinkingLevel);

            client.chat(List.of(LlmClient.Message.user("hi")), null);

            return MAPPER.readTree(server.takeRequest().getBody().readUtf8());
        }
    }

    /**
     * 显式 enabled 时请求体必须带 thinking.type=enabled，且是嵌套对象不是平铺字符串；
     * enabled 不指定强度，不发 reasoning_effort。
     */
    @Test
    void enabledThinkingLevelInjectsNestedObjectIntoRequestBody() throws Exception {
        JsonNode body = sentBody("glm-5.3", "enabled");

        JsonNode thinking = body.path("thinking");
        assertTrue(thinking.isObject(), "thinking 必须是嵌套对象 {type: ...}");
        assertEquals("enabled", thinking.path("type").asText());
        assertTrue(body.path("reasoning_effort").isMissingNode(), "enabled 不指定强度，交给服务端默认");
    }

    /**
     * 强度是与 thinking 同级的顶层字段，不是塞进 thinking 对象；同时必须带 thinking.type=enabled。
     */
    @Test
    void effortLevelSendsTopLevelReasoningEffort() throws Exception {
        JsonNode body = sentBody("glm-5.3", "high");

        assertEquals("enabled", body.path("thinking").path("type").asText());
        assertEquals("high", body.path("reasoning_effort").asText());
        assertTrue(body.path("thinking").path("reasoning_effort").isMissingNode(),
                "reasoning_effort 在顶层，不在 thinking 对象里");
    }

    /**
     * 支持关闭思考的模型，disabled 原样发送。
     */
    @Test
    void disabledThinkingLevelSendsDisabled() throws Exception {
        JsonNode body = sentBody("glm-5.1", "disabled");

        assertEquals("disabled", body.path("thinking").path("type").asText());
        assertTrue(body.path("reasoning_effort").isMissingNode());
    }

    /**
     * GLM-5.3 强制思考：标准端点对 disabled 返回 400（code 1210），所以改发 enabled + low——
     * 能做到的最省档，也是智谱迁移文档给的替代写法。-flash 同属 5.3 系列。
     */
    @Test
    void disabledOnGlm53FallsBackToLowEffort() throws Exception {
        for (String model : List.of("glm-5.3", "glm-5.3-flash")) {
            JsonNode body = sentBody(model, "disabled");

            assertEquals("enabled", body.path("thinking").path("type").asText(), model + " 不能发 disabled");
            assertEquals("low", body.path("reasoning_effort").asText(), model);
        }
    }

    /**
     * reasoning_effort 从 GLM-5.2 起才支持：更早的模型只发开关，不把它不认识的字段发过去。
     */
    @Test
    void effortLevelOmittedWhenModelLacksReasoningEffort() throws Exception {
        JsonNode body = sentBody("glm-5.1", "max");

        assertEquals("enabled", body.path("thinking").path("type").asText());
        assertTrue(body.path("reasoning_effort").isMissingNode());
    }

    @Test
    void thinkingCapabilitiesFollowModelGeneration() {
        assertFalse(new GLMClient("k", "glm-5.3").supportsDisablingThinking());
        assertFalse(new GLMClient("k", "GLM-5.3-FlashX").supportsDisablingThinking());
        assertTrue(new GLMClient("k", "glm-5.2").supportsDisablingThinking());

        assertTrue(new GLMClient("k", "glm-5.3").supportsReasoningEffort());
        assertTrue(new GLMClient("k", "glm-5.2").supportsReasoningEffort());
        assertFalse(new GLMClient("k", "glm-5.1").supportsReasoningEffort());
        assertFalse(new GLMClient("k", "glm-5v-turbo").supportsReasoningEffort());
    }

    /**
     * 未设置时不发送思考相关字段——跟随服务端默认，不干预。
     */
    @Test
    void unsetThinkingLevelOmitsFieldEntirely() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(doneStream());
            GLMClient client = new GLMClient("k", "glm-5.3", server.url("/v1").toString());

            client.chat(List.of(LlmClient.Message.user("hi")), null);

            JsonNode body = MAPPER.readTree(server.takeRequest().getBody().readUtf8());
            assertTrue(body.path("thinking").isMissingNode(),
                    "未显式配置时不应发送 thinking 字段，让服务端按模型默认处理");
            assertTrue(body.path("reasoning_effort").isMissingNode());
        }
    }

    /**
     * 非法取值按未设置处理，不把垃圾值发给服务端吃 400。medium 是最容易顺手敲的：
     * GLM-5.2 有这一档，GLM-5.3 标准端点对它直接 400。
     */
    @Test
    void invalidThinkingLevelIsIgnored() {
        assertNull(new GLMClient("k", "glm-5.3", null, "medium").getThinkingLevel());
    }

    /**
     * 大小写与空白归一到标准枚举；on/off 别名与非法值的归一是 Main 层职责
     * （见 ThinkingCommandTest），GLMClient 只接受标准值。
     */
    @Test
    void thinkingLevelIsNormalized() {
        assertEquals("enabled", new GLMClient("k", "glm-5.3", null, " Enabled ").getThinkingLevel());
        assertEquals("disabled", new GLMClient("k", "glm-5.3", null, "Disabled").getThinkingLevel());
        assertEquals("max", new GLMClient("k", "glm-5.3", null, " MAX ").getThinkingLevel());
    }

    /**
     * withThinkingLevel 只换级别，不动模型名和端点路由。
     */
    @Test
    void withThinkingLevelKeepsModelAndEndpoint() {
        GLMClient base = new GLMClient("k", "glm-5v-turbo", null);
        GLMClient replaced = base.withThinkingLevel("disabled");

        assertEquals("glm-5v-turbo", replaced.getModelName());
        assertEquals(base.getApiUrl(), replaced.getApiUrl(), "端点路由不能因切思考级别被重置");
        assertEquals("disabled", replaced.getThinkingLevel());
        assertNull(base.getThinkingLevel());
    }

    /**
     * 工厂链路：config.json 里 providers.glm.thinkingLevel=high 的客户端，
     * 实际发出的请求必须带 reasoning_effort=high。这是 /thinking high 落盘后的完整路径。
     */
    @Test
    void factoryPropagatesThinkingLevelFromConfig() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(doneStream());
            PaiCliConfig config = new PaiCliConfig();
            // baseUrl 指向 mock server，否则请求会打到真实 Coding 端点
            PaiCliConfig.ProviderConfig glm = new PaiCliConfig.ProviderConfig("k", server.url("/v1").toString(), "glm-5.3");
            glm.setThinkingLevel("high");
            config.getProviders().put("glm", glm);

            LlmClient client = LlmClientFactory.create("glm", config);
            assertTrue(client instanceof GLMClient);
            assertEquals("high", ((GLMClient) client).getThinkingLevel());

            ((GLMClient) client).chat(List.of(LlmClient.Message.user("hi")), null);
            JsonNode body = MAPPER.readTree(server.takeRequest().getBody().readUtf8());
            assertEquals("enabled", body.path("thinking").path("type").asText());
            assertEquals("high", body.path("reasoning_effort").asText());
        }
    }
}

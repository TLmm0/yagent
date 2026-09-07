package com.paicli.llm;

import com.paicli.config.PaiCliConfig;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class LlmClientFactoryTest {

    /**
     * glm-5v-turbo 走多模态端点而不是 Coding 端点。
     */
    @Test
    void createsGlm5vTurboClientWithMultimodalEndpoint() {
        PaiCliConfig config = new PaiCliConfig();
        config.getProviders().put("glm",
                new PaiCliConfig.ProviderConfig("test-glm-key", null, "glm-5v-turbo"));

        LlmClient client = LlmClientFactory.create("glm", config);

        GLMClient glmClient = assertInstanceOf(GLMClient.class, client);
        assertEquals("glm", glmClient.getProviderName());
        assertEquals("glm-5v-turbo", glmClient.getModelName());
        assertEquals("https://open.bigmodel.cn/api/paas/v4/chat/completions", glmClient.getApiUrl());
    }

    // 直接构造而不走工厂：PaiCliConfig.getBaseUrl() 会回退读环境变量与 .env，
    // 走工厂会让本机 GLM_BASE_URL 泄进断言。
    @Test
    void glmClientFallsBackToCodingEndpointWithoutBaseUrl() {
        GLMClient glmClient = new GLMClient("test-glm-key", "glm-5.2", null);

        assertEquals("glm-5.2", glmClient.getModelName());
        assertEquals("https://open.bigmodel.cn/api/coding/paas/v4/chat/completions", glmClient.getApiUrl());
    }

    /**
     * glm-5v 开头的模型自动走多模态端点。
     */
    @Test
    void glmClientRoutesMultimodalModelWithoutBaseUrl() {
        GLMClient glmClient = new GLMClient("test-glm-key", "glm-5v-turbo", null);

        assertEquals("https://open.bigmodel.cn/api/paas/v4/chat/completions", glmClient.getApiUrl());
    }

    /**
     * 显式 GLM_BASE_URL 优先于自动路由。
     * 用途：Coding Plan 套餐到期但持有推理资源包时，改走按量计费的标准端点。
     */
    @Test
    void createsGlmClientWithCustomBaseUrlOverridingCodingEndpoint() {
        PaiCliConfig config = new PaiCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("glm",
                new PaiCliConfig.ProviderConfig(
                        "test-glm-key",
                        "https://open.bigmodel.cn/api/paas/v4",
                        "glm-5.2"));

        LlmClient client = LlmClientFactory.create("glm", config);

        GLMClient glmClient = assertInstanceOf(GLMClient.class, client);
        assertEquals("glm-5.2", glmClient.getModelName());
        assertEquals("https://open.bigmodel.cn/api/paas/v4/chat/completions", glmClient.getApiUrl());
    }

    /**
     * 窗口按模型名分支：glm-5.2 / glm-5.3 是 1M，glm-5.1 与更早仍是 200K。
     * 写死成 200K 会让 ContextProfile 派生的压缩阈值提前 5.8 倍触发。
     */
    @Test
    void glmReportsOneMillionContextWindowForLongContextModels() {
        // 官方文档：glm-5.2 / glm-5.3 为 1M 窗口、128K 输出；glm-5.1 仍是 200K。
        assertEquals(1_000_000, new GLMClient("k", "glm-5.2", null).maxContextWindow());
        assertEquals(1_000_000, new GLMClient("k", "glm-5.3", null).maxContextWindow());
        assertEquals(200_000, new GLMClient("k", "glm-5.1", null).maxContextWindow());
        assertEquals(200_000, new GLMClient("k", "glm-4-flash", null).maxContextWindow());
    }

    /**
     * glm-5.3-flash 以 glm-5.3 开头，但官方未标注 1M，不能被前缀匹配顺带放大。
     * 保守取 200K：分支顺序必须把 flash 挡在前面。
     */
    @Test
    void glmFlashVariantDoesNotInheritOneMillionWindowFromItsPrefix() {
        // glm-5.3-flash 以 "glm-5.3" 开头，但官方未标注 1M——不能被前缀匹配顺带放大。
        assertEquals(200_000, new GLMClient("k", "glm-5.3-flash", null).maxContextWindow());
    }

    /**
     * 按配置创建 Step 客户端，并核对模型名、窗口、URL。
     */
    @Test
    void createsStepClientFromConfiguredProvider() {
        PaiCliConfig config = new PaiCliConfig();
        config.getProviders().put("step",
                new PaiCliConfig.ProviderConfig("test-step-key", null, "step-3.5-flash-2603"));

        LlmClient client = LlmClientFactory.create("step", config);

        StepClient stepClient = assertInstanceOf(StepClient.class, client);
        assertEquals("step", stepClient.getProviderName());
        assertEquals("step-3.5-flash-2603", stepClient.getModelName());
        assertEquals(256_000, stepClient.maxContextWindow());
        assertEquals(expectedStepChatUrl(config.getBaseUrl("step")), stepClient.getApiUrl());
    }

    /**
     * stepfun 别名归一到 step，自定义 baseUrl 生效。
     */
    @Test
    void createsStepClientFromStepfunAliasAndCustomBaseUrl() {
        PaiCliConfig config = new PaiCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("step",
                new PaiCliConfig.ProviderConfig(
                        "test-step-key",
                        "https://api.stepfun.com/step_plan/v1",
                        "step-router-v1"));

        LlmClient client = LlmClientFactory.create("stepfun", config);

        StepClient stepClient = assertInstanceOf(StepClient.class, client);
        assertEquals("step-router-v1", stepClient.getModelName());
        assertEquals("https://api.stepfun.com/step_plan/v1/chat/completions", stepClient.getApiUrl());
    }

    /**
     * moonshot 别名归一到 kimi。
     */
    @Test
    void createsKimiClientFromMoonshotAliasAndCustomBaseUrl() {
        PaiCliConfig config = new PaiCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("kimi",
                new PaiCliConfig.ProviderConfig(
                        "test-kimi-key",
                        "https://api.moonshot.ai/v1",
                        "kimi-k2.6"));

        LlmClient client = LlmClientFactory.create("moonshot", config);

        KimiClient kimiClient = assertInstanceOf(KimiClient.class, client);
        assertEquals("kimi", kimiClient.getProviderName());
        assertEquals("kimi-k2.6", kimiClient.getModelName());
        assertEquals(256_000, kimiClient.maxContextWindow());
    }

    /**
     * free-llm-api 别名归一到 freellmapi，本地网关 URL 拼接正确。
     */
    @Test
    void createsFreeLlmApiClientFromConfiguredProvider() {
        PaiCliConfig config = new PaiCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("freellmapi",
                new PaiCliConfig.ProviderConfig(
                        "test-free-key",
                        "http://localhost:5173/v1",
                        "auto"));

        LlmClient client = LlmClientFactory.create("free-llm-api", config);

        FreeLlmApiClient freeClient = assertInstanceOf(FreeLlmApiClient.class, client);
        assertEquals("freellmapi", freeClient.getProviderName());
        assertEquals("auto", freeClient.getModelName());
        assertEquals("http://localhost:5173/v1/chat/completions", freeClient.getApiUrl());
        assertEquals(128_000, freeClient.maxContextWindow());
    }

    /**
     * maas 别名归一到 xfyun，并带上 loraId；该 provider 不发送内置工具。
     */
    @Test
    void createsXfyunMaaSClientFromAliasAndConfiguredProvider() {
        PaiCliConfig config = new PaiCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("xfyun",
                new PaiCliConfig.ProviderConfig(
                        "test-xfyun-key",
                        "https://maas-api.cn-huabei-1.xf-yun.com/v2",
                        "Qwen3.6-35B-A3B"));
        config.getProviders().get("xfyun").setLoraId("0");

        LlmClient client = LlmClientFactory.create("maas", config);

        XfyunMaaSClient xfyunClient = assertInstanceOf(XfyunMaaSClient.class, client);
        assertEquals("xfyun", xfyunClient.getProviderName());
        assertEquals("Qwen3.6-35B-A3B", xfyunClient.getModelName());
        assertEquals("https://maas-api.cn-huabei-1.xf-yun.com/v2/chat/completions", xfyunClient.getApiUrl());
        assertEquals(128_000, xfyunClient.maxContextWindow());
        assertEquals(false, xfyunClient.supportsTools());
    }

    /**
     * agnes-ai 别名归一到 agnes，窗口 1M。
     */
    @Test
    void createsAgnesClientFromAliasAndConfiguredProvider() {
        PaiCliConfig config = new PaiCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("agnes",
                new PaiCliConfig.ProviderConfig(
                        "test-agnes-key",
                        "https://apihub.agnes-ai.com/v1",
                        "agnes-2.0-flash"));

        LlmClient client = LlmClientFactory.create("agnes-ai", config);

        AgnesClient agnesClient = assertInstanceOf(AgnesClient.class, client);
        assertEquals("agnes", agnesClient.getProviderName());
        assertEquals("agnes-2.0-flash", agnesClient.getModelName());
        assertEquals("https://apihub.agnes-ai.com/v1/chat/completions", agnesClient.getApiUrl());
        assertEquals(1_000_000, agnesClient.maxContextWindow());
    }

    /**
     * claude 别名归一到 anthropic。
     * 并断言它不继承 AbstractOpenAiCompatibleClient —— 这是唯一一个非 OpenAI 兼容的 provider。
     */
    @Test
    void createsAnthropicClientFromClaudeAlias() {
        PaiCliConfig config = new PaiCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("anthropic",
                new PaiCliConfig.ProviderConfig("test-anthropic-key", null, "claude-opus-5"));

        LlmClient client = LlmClientFactory.create("claude", config);

        AnthropicClient anthropicClient = assertInstanceOf(AnthropicClient.class, client);
        assertEquals("anthropic", anthropicClient.getProviderName());
        assertEquals("claude-opus-5", anthropicClient.getModelName());
        assertEquals(1_000_000, anthropicClient.maxContextWindow());
        // 唯一一个非 OpenAI-compatible provider，不应继承模板基类
        assertFalse(client instanceof AbstractOpenAiCompatibleClient);
    }

    /**
     * Anthropic 的窗口按模型分支：haiku 是 200K 而不是 1M。
     */
    @Test
    void anthropicHaikuReportsSmallerContextWindow() {
        PaiCliConfig config = new PaiCliConfig();
        config.setProviders(new LinkedHashMap<>());
        config.getProviders().put("anthropic",
                new PaiCliConfig.ProviderConfig("test-anthropic-key", null, "claude-haiku-4-5"));

        LlmClient client = LlmClientFactory.create("anthropic", config);

        assertEquals(200_000, client.maxContextWindow());
    }

    /**
     * 未知 provider 返回 null，由调用方决定如何提示。
     */
    @Test
    void returnsNullForUnknownProvider() {
        PaiCliConfig config = new PaiCliConfig();
        config.getProviders().put("unknown", new PaiCliConfig.ProviderConfig("test-key", null, "unknown-model"));

        assertNull(LlmClientFactory.create("unknown", config));
    }

    private static String expectedStepChatUrl(String baseUrl) {
        String normalized = baseUrl != null && !baseUrl.isBlank()
                ? baseUrl.trim()
                : "https://api.stepfun.com/v1";
        String withoutTrailingSlash = normalized.replaceAll("/+$", "");
        if (withoutTrailingSlash.endsWith("/chat/completions")) {
            return withoutTrailingSlash;
        }
        return withoutTrailingSlash + "/chat/completions";
    }
}

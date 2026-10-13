package com.paicli.llm;

import com.paicli.config.PaiCliConfig;

public class LlmClientFactory {

    private LlmClientFactory() {}

    public static LlmClient create(String provider, PaiCliConfig config) {
        if (provider == null) return null;

        String normalized = normalizeProvider(provider);
        String configuredProvider = provider.trim().toLowerCase();
        String apiKey = config.getApiKey(normalized);
        if ((apiKey == null || apiKey.isBlank()) && !configuredProvider.equals(normalized)) {
            apiKey = config.getApiKey(configuredProvider);
        }
        if (apiKey == null || apiKey.isBlank()) {
            return null;
        }

        String model = firstConfigured(config.getModel(normalized),
                configuredProvider.equals(normalized) ? null : config.getModel(configuredProvider));
        String baseUrl = firstConfigured(config.getBaseUrl(normalized),
                configuredProvider.equals(normalized) ? null : config.getBaseUrl(configuredProvider));
        String loraId = firstConfigured(config.getLoraId(normalized),
                configuredProvider.equals(normalized) ? null : config.getLoraId(configuredProvider));

        String thinkingLevel = config.getThinkingLevel(normalized);
        return switch (normalized) {
            case "glm" -> new GLMClient(apiKey, model, baseUrl, thinkingLevel);
            case "deepseek" -> new DeepSeekClient(apiKey, model);
            case "step" -> new StepClient(apiKey, model, baseUrl);
            case "kimi" -> new KimiClient(apiKey, model, baseUrl);
            case "freellmapi" -> new FreeLlmApiClient(apiKey, model, baseUrl);
            case "xfyun" -> new XfyunMaaSClient(apiKey, model, baseUrl, loraId);
            case "agnes" -> new AgnesClient(apiKey, model, baseUrl);
            // anthropic 不走 OpenAI-compatible，实现独立，见 AnthropicClient / AnthropicMessageConverter
            case "anthropic" -> new AnthropicClient(apiKey, model, baseUrl);
            default -> null;
        };
    }

    /**
     * 按显式的 provider / model / baseUrl 构造客户端，不读 config 里该 provider 的模型配置。
     *
     * <p>给 {@code spawn_agent} 的只读子 Agent 用：它可能跑在和主 Agent 不同的模型上，
     * 甚至同一个 provider 的另一条计费通道上（baseUrl 不同），所以不能复用
     * {@link #create(String, PaiCliConfig)} —— 那个方法会把 config 里的模型盖回来。
     * API Key 仍从 config 取，因为通道不同但账号是同一个。</p>
     *
     * @return 构造好的客户端；provider 不支持或没有对应 API Key 时返回 null
     */
    public static LlmClient createExplicit(String provider, String model, String baseUrl, PaiCliConfig config) {
        if (provider == null || provider.isBlank()) {
            return null;
        }
        String normalized = normalizeProvider(provider);
        String apiKey = config.getApiKey(normalized);
        if (apiKey == null || apiKey.isBlank()) {
            apiKey = config.getApiKey(provider.trim().toLowerCase());
        }
        if (apiKey == null || apiKey.isBlank()) {
            return null;
        }
        String loraId = config.getLoraId(normalized);
        String thinkingLevel = config.getThinkingLevel(normalized);
        return switch (normalized) {
            case "glm" -> new GLMClient(apiKey, model, baseUrl, thinkingLevel);
            case "deepseek" -> new DeepSeekClient(apiKey, model);
            case "step" -> new StepClient(apiKey, model, baseUrl);
            case "kimi" -> new KimiClient(apiKey, model, baseUrl);
            case "freellmapi" -> new FreeLlmApiClient(apiKey, model, baseUrl);
            case "xfyun" -> new XfyunMaaSClient(apiKey, model, baseUrl, loraId);
            case "agnes" -> new AgnesClient(apiKey, model, baseUrl);
            case "anthropic" -> new AnthropicClient(apiKey, model, baseUrl);
            default -> null;
        };
    }

    public static LlmClient createFromConfig(PaiCliConfig config) {
        LlmClient client = create(config.getDefaultProvider(), config);
        if (client != null) {
            return client;
        }

        for (String provider : new String[]{"glm", "deepseek", "step", "kimi", "freellmapi", "xfyun", "agnes", "anthropic"}) {
            client = create(provider, config);
            if (client != null) {
                return client;
            }
        }

        return null;
    }

    private static String normalizeProvider(String provider) {
        String normalized = provider.trim().toLowerCase();
        return switch (normalized) {
            case "stepfun", "step-fun" -> "step";
            case "moonshot", "moonshotai", "moonshot-ai" -> "kimi";
            case "free-llm-api", "free_llm_api", "freellm", "free-llm" -> "freellmapi";
            case "xfyun-maas", "xfyun_maas", "iflytek", "iflytek-maas", "iflytek_maas", "maas" -> "xfyun";
            case "agnes-ai", "agnes_ai", "sapiens", "sapiens-ai", "sapiens_ai" -> "agnes";
            case "claude", "claude-code", "anthropic-ai" -> "anthropic";
            default -> normalized;
        };
    }

    private static String firstConfigured(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return fallback;
    }
}

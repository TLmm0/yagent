package com.paicli.llm;

public class KimiClient extends AbstractOpenAiCompatibleClient {

    private static final String DEFAULT_BASE_URL = "https://api.moonshot.ai/v1";
    private static final String DEFAULT_MODEL = "kimi-k2.6";
    private final String apiKey;
    private final String model;
    private final String apiUrl;

    public KimiClient(String apiKey) {
        this(apiKey, DEFAULT_MODEL, DEFAULT_BASE_URL);
    }

    public KimiClient(String apiKey, String model, String baseUrl) {
        this.apiKey = apiKey;
        this.model = model != null && !model.isBlank() ? model : DEFAULT_MODEL;
        this.apiUrl = toChatCompletionsUrl(baseUrl);
    }

    @Override
    protected String getApiUrl() {
        return apiUrl;
    }

    @Override
    protected String getModel() {
        return model;
    }

    @Override
    protected String getApiKey() {
        return apiKey;
    }

    @Override
    protected boolean shouldSendReasoningContentInRequestHistory() {
        return true;
    }

    @Override
    public String getModelName() {
        return model;
    }

    @Override
    public String getProviderName() {
        return "kimi";
    }

    /** Kimi 的余额挂在 data 下，另给代金券/现金拆分。 */
    @Override
    public AccountBalance queryBalance() {
        try {
            com.fasterxml.jackson.databind.JsonNode root = BalanceHttp.get(
                    "https://api.moonshot.cn/v1/users/me/balance", apiKey, BalanceHttp.Auth.BEARER);
            com.fasterxml.jackson.databind.JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                return AccountBalance.error("kimi", "响应里没有 data");
            }
            com.fasterxml.jackson.databind.JsonNode available = data.has("available_balance")
                    ? data.path("available_balance")
                    : data.path("total_balance");
            String detail = "  现金: " + data.path("cash_balance").asText("?")
                    + "\n  代金券: " + data.path("voucher_balance").asText("?");
            return AccountBalance.amount("kimi", available.asText("?") + " CNY", detail);
        } catch (Exception e) {
            return AccountBalance.error("kimi", e.getMessage() == null ? "未知错误" : e.getMessage());
        }
    }

    @Override
    public int maxContextWindow() {
        return 256_000;
    }

    @Override
    public boolean supportsPromptCaching() {
        return true;
    }

    @Override
    public String promptCacheMode() {
        return "moonshot-context-cache";
    }

    private static String toChatCompletionsUrl(String baseUrl) {
        String normalized = baseUrl != null && !baseUrl.isBlank() ? baseUrl.trim() : DEFAULT_BASE_URL;
        String withoutTrailingSlash = normalized.replaceAll("/+$", "");
        if (withoutTrailingSlash.endsWith("/chat/completions")) {
            return withoutTrailingSlash;
        }
        return withoutTrailingSlash + "/chat/completions";
    }
}

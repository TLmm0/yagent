package com.paicli.llm;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;

import java.util.List;

public class DeepSeekClient extends AbstractOpenAiCompatibleClient {

    private static final String API_URL = "https://api.deepseek.com/chat/completions";
    private static final String DEFAULT_MODEL = "deepseek-v4-flash";
    private static final OkHttpClient HTTP_1_1_CLIENT = SHARED_HTTP_CLIENT.newBuilder()
            .protocols(List.of(Protocol.HTTP_1_1))
            .build();
    private final String apiKey;
    private final String model;
    private final String apiUrl;

    public DeepSeekClient(String apiKey) {
        this(apiKey, DEFAULT_MODEL);
    }

    public DeepSeekClient(String apiKey, String model) {
        this(apiKey, model, API_URL);
    }

    DeepSeekClient(String apiKey, String model, String apiUrl) {
        this.apiKey = apiKey;
        this.model = model != null && !model.isBlank() ? model : DEFAULT_MODEL;
        this.apiUrl = apiUrl != null && !apiUrl.isBlank() ? apiUrl : API_URL;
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
    public boolean supportsImageInput() {
        return false;
    }

    @Override
    protected OkHttpClient httpClient() {
        return HTTP_1_1_CLIENT;
    }

    @Override
    public String getModelName() {
        return model;
    }

    @Override
    public String getProviderName() {
        return "deepseek";
    }

    /** DeepSeek 给真金额，且把赠金和充值分开列——快用完时这个拆分决定要不要充值。 */
    @Override
    public AccountBalance queryBalance() {
        try {
            com.fasterxml.jackson.databind.JsonNode root = BalanceHttp.get(
                    "https://api.deepseek.com/user/balance", apiKey, BalanceHttp.Auth.BEARER);
            com.fasterxml.jackson.databind.JsonNode infos = root.path("balance_infos");
            if (!infos.isArray() || infos.isEmpty()) {
                return AccountBalance.error("deepseek", "响应里没有 balance_infos");
            }
            com.fasterxml.jackson.databind.JsonNode info = infos.get(0);
            String currency = info.path("currency").asText("CNY");
            String total = info.path("total_balance").asText("?");
            String summary = total + " " + currency;
            if (!root.path("is_available").asBoolean(true)) {
                summary += "（账户当前不可用）";
            }
            String detail = "  赠金: " + info.path("granted_balance").asText("?") + " " + currency
                    + "\n  充值: " + info.path("topped_up_balance").asText("?") + " " + currency;
            return AccountBalance.amount("deepseek", summary, detail);
        } catch (Exception e) {
            return AccountBalance.error("deepseek", e.getMessage() == null ? "未知错误" : e.getMessage());
        }
    }

    @Override
    public int maxContextWindow() {
        return 1_000_000;
    }

    @Override
    public boolean supportsPromptCaching() {
        return true;
    }

    @Override
    public String promptCacheMode() {
        return "automatic-prefix-cache";
    }

}

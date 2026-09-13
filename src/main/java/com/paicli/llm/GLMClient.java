package com.paicli.llm;

public class GLMClient extends AbstractOpenAiCompatibleClient {

    private static final String CODING_API_URL = "https://open.bigmodel.cn/api/coding/paas/v4/chat/completions";
    private static final String MULTIMODAL_API_URL = "https://open.bigmodel.cn/api/paas/v4/chat/completions";
    private static final String DEFAULT_MODEL = "glm-5.1";
    private final String apiKey;
    private final String model;
    private final String apiUrl;

    public GLMClient(String apiKey) {
        this(apiKey, DEFAULT_MODEL);
    }

    public GLMClient(String apiKey, String model) {
        this(apiKey, model, null);
    }

    public GLMClient(String apiKey, String model, String baseUrl) {
        this.apiKey = apiKey;
        this.model = model != null && !model.isBlank() ? model : DEFAULT_MODEL;
        // 显式配置 GLM_BASE_URL 时优先，用于绕开 Coding Plan 通道走按量计费的标准推理端点。
        this.apiUrl = baseUrl != null && !baseUrl.isBlank()
                ? toChatCompletionsUrl(baseUrl)
                : selectApiUrl(this.model);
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
    public String getModelName() {
        return model;
    }

    @Override
    public String getProviderName() {
        return "glm";
    }

    /**
     * 智谱没有公开的账户接口，这里用的是控制台自己调的 {@code /api/biz/tokenAccounts/list/my}。
     *
     * <p><b>选它而不是别的几个，是实测出来的：</b>{@code /api/monitor/usage/quota/limit} 只服务
     * Coding Plan 订阅用户（资源包用户会收到「当前用户不存在coding plan」）；
     * {@code /api/biz/account/query-customer-account-report} 只给现金余额，资源包用户那里恒为 0；
     * {@code getTokenMagnitude} 给的是商品面额而不是本人余量；
     * {@code /api/biz/customer/accountSet} 直接回「APIKey not allow access」。
     * 只有这一个既认 API Key、又给本人的资源包余量。</p>
     *
     * <p>鉴权是 {@link BalanceHttp.Auth#RAW}：key 原样放 Authorization，加 Bearer 前缀会 401，
     * 而 401 和「没配 key」的症状分不开，很难查。</p>
     *
     * <p>返回 {@link AccountBalance#quota} 而不是 amount：资源包按 token 计量，不是钱。</p>
     */
    @Override
    public AccountBalance queryBalance() {
        try {
            com.fasterxml.jackson.databind.JsonNode root = BalanceHttp.get(
                    "https://open.bigmodel.cn/api/biz/tokenAccounts/list/my"
                            + "?pageNum=1&pageSize=50&filterEnabled=false",
                    apiKey, BalanceHttp.Auth.RAW);
            com.fasterxml.jackson.databind.JsonNode rows = root.path("rows");
            if (!rows.isArray() || rows.isEmpty()) {
                return AccountBalance.error("glm", "账户下没有资源包");
            }

            String current = model == null ? "" : model.trim().toLowerCase(java.util.Locale.ROOT);
            long matchedRemaining = 0;
            long matchedTotal = 0;
            boolean matched = false;
            StringBuilder detail = new StringBuilder();

            for (com.fasterxml.jackson.databind.JsonNode row : rows) {
                if (!"EFFECTIVE".equals(row.path("status").asText(""))) {
                    continue;  // 过期或冻结的包不该算进可用余量
                }
                long remaining = row.path("tokenBalance").asLong(0);
                long total = row.path("tokensMagnitude").asLong(0);
                String suitable = row.path("suitableModel").asText("").trim().toLowerCase(java.util.Locale.ROOT);
                String name = row.path("resourcePackageName").asText("资源包");
                // 按 suitableModel 匹配当前模型：账户下常有多个不同模型的包，
                // 把它们加在一起显示会让人以为当前模型还有很多额度。
                boolean hit = !current.isEmpty() && !suitable.isEmpty() && current.equals(suitable);
                if (hit) {
                    matched = true;
                    matchedRemaining += remaining;
                    matchedTotal += total;
                }
                detail.append(hit ? "  ▸ " : "    ")
                        .append(name)
                        .append(": ").append(formatTokens(remaining))
                        .append(" / ").append(formatTokens(total))
                        .append("  到期 ").append(row.path("expirationTime").asText("?").replace("T", " "))
                        .append('\n');
            }

            if (detail.length() == 0) {
                return AccountBalance.error("glm", "没有生效中的资源包");
            }
            String summary = matched
                    ? formatTokens(matchedRemaining) + " / " + formatTokens(matchedTotal)
                            + " tokens（" + model + "）"
                    : "当前模型 " + model + " 没有对应资源包，见下方全部";
            return AccountBalance.quota("glm", summary, detail.toString().stripTrailing());
        } catch (Exception e) {
            return AccountBalance.error("glm", e.getMessage() == null ? "未知错误" : e.getMessage());
        }
    }

    /** 2000 万这种数量级读起来费劲，按万/亿折一下。 */
    static String formatTokens(long tokens) {
        if (tokens >= 100_000_000L) {
            return String.format(java.util.Locale.ROOT, "%.2f亿", tokens / 100_000_000.0);
        }
        if (tokens >= 10_000L) {
            return String.format(java.util.Locale.ROOT, "%.1f万", tokens / 10_000.0);
        }
        return Long.toString(tokens);
    }

    @Override
    public int maxContextWindow() {
        String normalized = model == null ? "" : model.trim().toLowerCase();
        // glm-5.3-flash 官方文档未标注 1M，保守按 200K 处理；必须排在 glm-5.3 前面。
        if (normalized.startsWith("glm-5.3-flash")) {
            return 200_000;
        }
        if (normalized.startsWith("glm-5.2") || normalized.startsWith("glm-5.3")) {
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
        return "glm-prompt-cache";
    }

    @Override
    protected String toImageUrl(LlmClient.ContentPart part) {
        if (isGlm5v() && "image_base64".equals(part.type())) {
            return part.imageBase64();
        }
        return super.toImageUrl(part);
    }

    private static String toChatCompletionsUrl(String baseUrl) {
        String withoutTrailingSlash = baseUrl.trim().replaceAll("/+$", "");
        if (withoutTrailingSlash.endsWith("/chat/completions")) {
            return withoutTrailingSlash;
        }
        return withoutTrailingSlash + "/chat/completions";
    }

    private static String selectApiUrl(String model) {
        String normalized = model == null ? "" : model.trim().toLowerCase();
        if (normalized.startsWith("glm-5v")) {
            return MULTIMODAL_API_URL;
        }
        return CODING_API_URL;
    }

    private boolean isGlm5v() {
        return model != null && model.trim().toLowerCase().startsWith("glm-5v");
    }
}

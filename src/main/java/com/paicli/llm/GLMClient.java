package com.paicli.llm;

public class GLMClient extends AbstractOpenAiCompatibleClient {

    private static final String CODING_API_URL = "https://open.bigmodel.cn/api/coding/paas/v4/chat/completions";
    private static final String MULTIMODAL_API_URL = "https://open.bigmodel.cn/api/paas/v4/chat/completions";
    private static final String DEFAULT_MODEL = "glm-5.3";
    private static final java.util.Set<String> THINKING_LEVELS =
            java.util.Set.of("enabled", "disabled", "low", "high", "max");
    private static final java.util.Set<String> EFFORT_LEVELS = java.util.Set.of("low", "high", "max");
    private final String apiKey;
    private final String model;
    private final String apiUrl;
    /**
     * GLM 思考级别：{@code enabled} / {@code disabled} 是开关，{@code low} / {@code high} / {@code max}
     * 是思考强度（隐含开启思考）。null 表示不干预——请求体不带思考相关字段，由服务端按模型默认行为处理。
     * 不支持的取值同样按不干预处理，避免把非法值发给服务端吃 400。
     */
    private final String thinkingLevel;

    public GLMClient(String apiKey) {
        this(apiKey, DEFAULT_MODEL);
    }

    public GLMClient(String apiKey, String model) {
        this(apiKey, model, null);
    }

    public GLMClient(String apiKey, String model, String baseUrl) {
        this(apiKey, model, baseUrl, null);
    }

    public GLMClient(String apiKey, String model, String baseUrl, String thinkingLevel) {
        this.apiKey = apiKey;
        this.model = model != null && !model.isBlank() ? model : DEFAULT_MODEL;
        // 显式配置 GLM_BASE_URL 时优先，用于绕开 Coding Plan 通道走按量计费的标准推理端点。
        this.apiUrl = baseUrl != null && !baseUrl.isBlank()
                ? toChatCompletionsUrl(baseUrl)
                : selectApiUrl(this.model);
        this.thinkingLevel = normalizeThinkingLevel(thinkingLevel);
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

    /** 测试与状态展示用；原始入参已在构造时归一。 */
    public String getThinkingLevel() {
        return thinkingLevel;
    }

    /**
     * 返回仅替换思考级别的新实例，其余（key / 模型 / 端点路由）原样保留。
     *
     * <p>给 /thinking 热替换用：客户端是不可变对象，切换级别 = 换一个实例。
     * apiUrl 以 {@code /chat/completions} 结尾，再作为 baseUrl 传入是幂等的
     * （见 {@link #toChatCompletionsUrl}），不需要单独保留原始 baseUrl。</p>
     */
    public GLMClient withThinkingLevel(String newLevel) {
        return new GLMClient(apiKey, model, apiUrl, newLevel);
    }

    /**
     * 开关走嵌套对象 {@code thinking: {"type": "enabled" | "disabled"}}，强度走与它同级的顶层字段
     * {@code reasoning_effort}。只有用户显式切换过才发送。
     *
     * <p>GLM-5.3 强制思考：标准端点收到 disabled 直接 400（code 1210「该模型始终思考，不支持关闭思考；
     * 请使用 low、high 或 max。」），Coding Plan 端点不报错但仍有少量思考，效果约等于 low。所以对它
     * 把 disabled 改发 enabled + low，这也是智谱迁移文档给的替代写法。两个端点 2026-10-12 实测。</p>
     */
    @Override
    protected void customizeRequestBody(com.fasterxml.jackson.databind.node.ObjectNode requestBody) {
        if (thinkingLevel == null) {
            return;
        }
        String level = "disabled".equals(thinkingLevel) && !supportsDisablingThinking() ? "low" : thinkingLevel;
        requestBody.putObject("thinking").put("type", "disabled".equals(level) ? "disabled" : "enabled");
        if (EFFORT_LEVELS.contains(level) && supportsReasoningEffort()) {
            requestBody.put("reasoning_effort", level);
        }
    }

    /** GLM-5.3 系列（含 -flash / -flashx）强制思考，不接受 {@code thinking.type=disabled}。 */
    public boolean supportsDisablingThinking() {
        return !model.trim().toLowerCase(java.util.Locale.ROOT).startsWith("glm-5.3");
    }

    /**
     * {@code reasoning_effort} 从 GLM-5.2 起才支持，更早的模型只发开关、强度不生效。
     * 两代的可选值也不同：GLM-5.3 只收 low / high / max，其余取值 400；GLM-5.2 还有
     * none / minimal / medium / xhigh。这里只用两代共有的三档。
     */
    public boolean supportsReasoningEffort() {
        String normalized = model.trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.startsWith("glm-5.2") || normalized.startsWith("glm-5.3");
    }

    private static String normalizeThinkingLevel(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return THINKING_LEVELS.contains(normalized) ? normalized : null;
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

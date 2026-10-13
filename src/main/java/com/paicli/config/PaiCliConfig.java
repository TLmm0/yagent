package com.paicli.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class PaiCliConfig {

    private static final Path CONFIG_DIR = Path.of(System.getProperty("user.home"), ".paicli");
    private static final Path CONFIG_FILE = CONFIG_DIR.resolve("config.json");
    private static final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private String defaultProvider = "glm";
    private Map<String, ProviderConfig> providers = new LinkedHashMap<>();
    private AgentBudgetConfig agentBudget = new AgentBudgetConfig();
    private SubAgentConfig subAgent = new SubAgentConfig();

    /**
     * 只读探索子 Agent（{@code spawn_agent}）单独使用的模型。
     *
     * <p>探索是低难度高吞吐的活——grep、读文件、写摘要，不需要主 Agent 那档推理能力。
     * 单独配一个便宜模型能显著降低成本。三个字段都留空时子 Agent 沿用主 Agent 的模型。</p>
     *
     * <p>{@code baseUrl} 单独留一个字段是因为同一个 provider 可能有多条计费通道
     * （例如 GLM 的编程套餐端点与标准推理端点），资源包只在其中一条上生效。</p>
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SubAgentConfig {
        private String provider;
        private String model;
        private String baseUrl;

        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

        /** provider 和 model 都给了才算配置过；只给一个不足以构造客户端。 */
        public boolean isConfigured() {
            return provider != null && !provider.isBlank()
                    && model != null && !model.isBlank();
        }
    }

    /**
     * Agent 循环安全阀的持久化配置，对应 {@code com.paicli.agent.AgentBudget} 的三个系统属性。
     *
     * <p>三个值都用 0 表示"未配置"：tokenBudget / hardMaxIterations 未配置即不限制，
     * stagnationWindow 未配置即用 AgentBudget 内置的 3。启动时 Main 会把非 0 的值回填成
     * 系统属性，但不覆盖启动命令行上已经显式给出的 {@code -D}。</p>
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AgentBudgetConfig {
        private int tokenBudget;
        private int hardMaxIterations;
        private int stagnationWindow;

        public int getTokenBudget() { return tokenBudget; }
        public void setTokenBudget(int tokenBudget) { this.tokenBudget = tokenBudget; }
        public int getHardMaxIterations() { return hardMaxIterations; }
        public void setHardMaxIterations(int hardMaxIterations) { this.hardMaxIterations = hardMaxIterations; }
        public int getStagnationWindow() { return stagnationWindow; }
        public void setStagnationWindow(int stagnationWindow) { this.stagnationWindow = stagnationWindow; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ProviderConfig {
        private String apiKey;
        private String baseUrl;
        private String model;
        private String loraId;
        private double temperature = 0.7;  // 默认温度
        private int maxTokens = 8192;      // 默认最大 token 数

        /**
         * 思考级别（GLM 的 thinking 开关与 reasoning_effort 强度）。
         *
         * <p>取值 {@code enabled} / {@code disabled} / {@code low} / {@code high} / {@code max}；
         * null 或空表示不干预——请求里不带思考相关字段，由服务端按模型默认行为处理。当前只有 GLM
         * 系列客户端读取该字段注入请求，其它 provider 先记录不生效。</p>
         */
        private String thinkingLevel;

        public ProviderConfig() {}

        public ProviderConfig(String apiKey, String baseUrl, String model) {
            this.apiKey = apiKey;
            this.baseUrl = baseUrl;
            this.model = model;
        }

        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getLoraId() { return loraId; }
        public void setLoraId(String loraId) { this.loraId = loraId; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
        public String getThinkingLevel() { return thinkingLevel; }
        public void setThinkingLevel(String thinkingLevel) { this.thinkingLevel = thinkingLevel; }
    }

    public String getDefaultProvider() { return defaultProvider; }
    public void setDefaultProvider(String defaultProvider) { this.defaultProvider = defaultProvider; }
    public Map<String, ProviderConfig> getProviders() { return providers; }
    public void setProviders(Map<String, ProviderConfig> providers) { this.providers = providers; }
    public AgentBudgetConfig getAgentBudget() {
        if (agentBudget == null) {
            agentBudget = new AgentBudgetConfig();
        }
        return agentBudget;
    }
    public void setAgentBudget(AgentBudgetConfig agentBudget) { this.agentBudget = agentBudget; }
    public SubAgentConfig getSubAgent() {
        if (subAgent == null) {
            subAgent = new SubAgentConfig();
        }
        return subAgent;
    }
    public void setSubAgent(SubAgentConfig subAgent) { this.subAgent = subAgent; }

    public String getApiKey(String provider) {
        ProviderConfig providerConfig = providers.get(provider);
        if (providerConfig != null && providerConfig.getApiKey() != null && !providerConfig.getApiKey().isBlank()) {
            return providerConfig.getApiKey();
        }
        return loadApiKeyFromEnv(provider);
    }

    public String getModel(String provider) {
        ProviderConfig providerConfig = providers.get(provider);
        if (providerConfig != null && providerConfig.getModel() != null && !providerConfig.getModel().isBlank()) {
            return providerConfig.getModel();
        }
        return loadModelFromEnv(provider);
    }

    public String getBaseUrl(String provider) {
        ProviderConfig providerConfig = providers.get(provider);
        if (providerConfig != null && providerConfig.getBaseUrl() != null && !providerConfig.getBaseUrl().isBlank()) {
            return providerConfig.getBaseUrl();
        }
        return loadBaseUrlFromEnv(provider);
    }

    public String getLoraId(String provider) {
        ProviderConfig providerConfig = providers.get(provider);
        if (providerConfig != null && providerConfig.getLoraId() != null && !providerConfig.getLoraId().isBlank()) {
            return providerConfig.getLoraId();
        }
        return loadLoraIdFromEnv(provider);
    }

    /**
     * 读取 provider 的思考级别设置。只从 config.json 取，不走 env 回退——
     * 思考级别是用户在会话里用 {@code /thinking} 显式切的，不该被环境变量悄悄盖掉。
     */
    public String getThinkingLevel(String provider) {
        ProviderConfig providerConfig = providers.get(provider);
        if (providerConfig != null && providerConfig.getThinkingLevel() != null
                && !providerConfig.getThinkingLevel().isBlank()) {
            return providerConfig.getThinkingLevel().trim();
        }
        return null;
    }

    public static PaiCliConfig load() {
        if (Files.exists(CONFIG_FILE)) {
            try {
                return mapper.readValue(CONFIG_FILE.toFile(), PaiCliConfig.class);
            } catch (IOException e) {
                System.err.println("⚠️ 配置文件读取失败，使用默认配置: " + e.getMessage());
            }
        }
        return new PaiCliConfig();
    }

    public void save() {
        try {
            Files.createDirectories(CONFIG_DIR);
            mapper.writeValue(CONFIG_FILE.toFile(), this);
        } catch (IOException e) {
            System.err.println("⚠️ 配置保存失败: " + e.getMessage());
        }
    }

    private static String loadModelFromEnv(String provider) {
        String envKey = switch (provider.toLowerCase()) {
            case "glm" -> "GLM_MODEL";
            case "deepseek" -> "DEEPSEEK_MODEL";
            case "kimi" -> "KIMI_MODEL";
            case "freellmapi" -> "FREELLMAPI_MODEL";
            case "xfyun" -> "XFYUN_MAAS_MODEL";
            default -> provider.toUpperCase() + "_MODEL";
        };

        String envValue = System.getenv(envKey);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        String dotEnvValue = readFromDotEnv(envKey);
        if (dotEnvValue != null && !dotEnvValue.isBlank()) {
            return dotEnvValue.trim();
        }

        if ("kimi".equalsIgnoreCase(provider)) {
            String moonshotValue = System.getenv("MOONSHOT_MODEL");
            if (moonshotValue != null && !moonshotValue.isBlank()) {
                return moonshotValue.trim();
            }
            String moonshotDotEnvValue = readFromDotEnv("MOONSHOT_MODEL");
            if (moonshotDotEnvValue != null && !moonshotDotEnvValue.isBlank()) {
                return moonshotDotEnvValue.trim();
            }
        }

        if ("xfyun".equalsIgnoreCase(provider)) {
            String xfyunValue = System.getenv("XFYUN_MODEL");
            if (xfyunValue != null && !xfyunValue.isBlank()) {
                return xfyunValue.trim();
            }
            String xfyunDotEnvValue = readFromDotEnv("XFYUN_MODEL");
            if (xfyunDotEnvValue != null && !xfyunDotEnvValue.isBlank()) {
                return xfyunDotEnvValue.trim();
            }
        }

        return null;
    }

    private static String loadApiKeyFromEnv(String provider) {
        String envKey = switch (provider.toLowerCase()) {
            case "glm" -> "GLM_API_KEY";
            case "deepseek" -> "DEEPSEEK_API_KEY";
            case "step" -> "STEP_API_KEY";
            case "kimi" -> "KIMI_API_KEY";
            case "freellmapi" -> "FREELLMAPI_API_KEY";
            case "xfyun" -> "XFYUN_MAAS_API_KEY";
            default -> provider.toUpperCase() + "_API_KEY";
        };

        String envValue = System.getenv(envKey);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        String dotEnvValue = readFromDotEnv(envKey);
        if (dotEnvValue != null && !dotEnvValue.isBlank()) {
            return dotEnvValue.trim();
        }

        if ("kimi".equalsIgnoreCase(provider)) {
            String moonshotValue = System.getenv("MOONSHOT_API_KEY");
            if (moonshotValue != null && !moonshotValue.isBlank()) {
                return moonshotValue.trim();
            }
            String moonshotDotEnvValue = readFromDotEnv("MOONSHOT_API_KEY");
            if (moonshotDotEnvValue != null && !moonshotDotEnvValue.isBlank()) {
                return moonshotDotEnvValue.trim();
            }
        }

        if ("xfyun".equalsIgnoreCase(provider)) {
            String xfyunValue = System.getenv("XFYUN_API_KEY");
            if (xfyunValue != null && !xfyunValue.isBlank()) {
                return xfyunValue.trim();
            }
            String xfyunDotEnvValue = readFromDotEnv("XFYUN_API_KEY");
            if (xfyunDotEnvValue != null && !xfyunDotEnvValue.isBlank()) {
                return xfyunDotEnvValue.trim();
            }
        }

        return null;
    }

    private static String loadBaseUrlFromEnv(String provider) {
        String envKey = switch (provider.toLowerCase()) {
            case "step" -> "STEP_BASE_URL";
            case "kimi" -> "KIMI_BASE_URL";
            case "freellmapi" -> "FREELLMAPI_BASE_URL";
            case "xfyun" -> "XFYUN_MAAS_BASE_URL";
            default -> provider.toUpperCase() + "_BASE_URL";
        };

        String envValue = System.getenv(envKey);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        String dotEnvValue = readFromDotEnv(envKey);
        if (dotEnvValue != null && !dotEnvValue.isBlank()) {
            return dotEnvValue.trim();
        }

        if ("kimi".equalsIgnoreCase(provider)) {
            String moonshotValue = System.getenv("MOONSHOT_BASE_URL");
            if (moonshotValue != null && !moonshotValue.isBlank()) {
                return moonshotValue.trim();
            }
            String moonshotDotEnvValue = readFromDotEnv("MOONSHOT_BASE_URL");
            if (moonshotDotEnvValue != null && !moonshotDotEnvValue.isBlank()) {
                return moonshotDotEnvValue.trim();
            }
        }

        if ("xfyun".equalsIgnoreCase(provider)) {
            String xfyunValue = System.getenv("XFYUN_BASE_URL");
            if (xfyunValue != null && !xfyunValue.isBlank()) {
                return xfyunValue.trim();
            }
            String xfyunDotEnvValue = readFromDotEnv("XFYUN_BASE_URL");
            if (xfyunDotEnvValue != null && !xfyunDotEnvValue.isBlank()) {
                return xfyunDotEnvValue.trim();
            }
        }

        return null;
    }

    private static String loadLoraIdFromEnv(String provider) {
        if (!"xfyun".equalsIgnoreCase(provider)) {
            return null;
        }

        String envValue = System.getenv("XFYUN_MAAS_LORA_ID");
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        String dotEnvValue = readFromDotEnv("XFYUN_MAAS_LORA_ID");
        if (dotEnvValue != null && !dotEnvValue.isBlank()) {
            return dotEnvValue.trim();
        }

        String xfyunValue = System.getenv("XFYUN_LORA_ID");
        if (xfyunValue != null && !xfyunValue.isBlank()) {
            return xfyunValue.trim();
        }

        String xfyunDotEnvValue = readFromDotEnv("XFYUN_LORA_ID");
        if (xfyunDotEnvValue != null && !xfyunDotEnvValue.isBlank()) {
            return xfyunDotEnvValue.trim();
        }
        return null;
    }

    private static String readFromDotEnv(String key) {
        File[] envFiles = { new File(".env"), new File(System.getProperty("user.home"), ".env") };
        for (File envFile : envFiles) {
            if (!envFile.exists()) continue;
            try (BufferedReader reader = new BufferedReader(new FileReader(envFile))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    if (line.startsWith(key + "=")) {
                        return line.substring((key + "=").length()).trim();
                    }
                }
            } catch (IOException ignored) {}
        }
        return null;
    }
}

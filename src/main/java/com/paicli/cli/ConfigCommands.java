package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.config.PaiCliConfig;
import com.paicli.hitl.SwitchableHitlHandler;
import com.paicli.llm.LlmClient;
import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClientFactory;
import com.paicli.render.Renderer;
import com.paicli.skill.SkillRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * `/config`、`/model`、`/thinking` 与子 Agent 模型配置。
 * 从 {@link Main} 拆出。
 */
final class ConfigCommands {

    private ConfigCommands() {
    }

    /**
     * /config 命令处理：用 renderer.openPalette 展示当前配置项列表。
     * 当前是只读视图——选中一项后提示对应的 CLI 命令，由用户自己执行。
     */
    static void handleConfigPalette(Renderer renderer,
                                    PaiCliConfig config,
                                    LlmClient llmClient,
                                    SwitchableHitlHandler hitlHandler,
                                    com.paicli.skill.SkillRegistry skillRegistry) {
        var items = java.util.List.of(
                "模型: " + (llmClient == null ? "(none)" : llmClient.getModelName() + " / " + llmClient.getProviderName()),
                "默认 Provider: " + (config == null ? "(none)" : config.getDefaultProvider()),
                "HITL: " + (hitlHandler.isEnabled() ? "ON" : "OFF"),
                "Skill 启用数: " + (skillRegistry == null ? 0 : skillRegistry.enabledSkills().size()),
                "渲染器: " + renderer.getClass().getSimpleName(),
                "配置文件: ~/.paicli/config.json (只读视图，编辑请用编辑器)"
        );
        int selected = renderer.openPalette("配置 / config", items);
        if (selected < 0) {
            renderer.stream().println("(已关闭)");
            return;
        }
        String hint = switch (selected) {
            case 0, 1 -> "💡 GLM: /model glm-5.3 / /model glm-5v-turbo；其它: /model deepseek|step|kimi|freellmapi|xfyun|agnes 读取配置模型";
            case 2 -> "💡 切换 HITL: /hitl on / /hitl off";
            case 3 -> "💡 管理 Skill: /skill list / /skill on <name> / /skill off <name>";
            case 4 -> "💡 切换渲染器（重启后生效）: PAICLI_RENDERER=inline|lanterna|plain";
            case 5 -> "💡 当前不在 TUI 内编辑 config.json，建议在编辑器里改完重启";
            default -> "(unknown)";
        };
        renderer.stream().println(hint);
    }

    static String handleConfigCommand(PaiCliConfig config, String payload) {
        List<String> args = splitArgs(payload == null ? "" : payload);
        if (!args.isEmpty() && "subagent".equalsIgnoreCase(args.get(0))) {
            return handleSubAgentConfigCommand(config, args);
        }
        ProviderConfigUpdate update = parseProviderConfigUpdate(payload);
        if (update.error() != null) {
            return "❌ " + update.error() + "\n" + providerConfigUsage();
        }

        PaiCliConfig.ProviderConfig providerConfig = ensureProviderConfig(config, update.provider());
        if (update.apiKey() != null) {
            providerConfig.setApiKey(update.apiKey());
        }
        if (update.baseUrl() != null) {
            providerConfig.setBaseUrl(update.baseUrl());
        }
        if (update.model() != null) {
            providerConfig.setModel(update.model());
        }
        if (update.loraId() != null) {
            providerConfig.setLoraId(update.loraId());
        }
        if (update.setDefault()) {
            config.setDefaultProvider(update.provider());
        }
        config.save();

        StringBuilder out = new StringBuilder();
        out.append("✅ 已保存 provider 配置: ").append(update.provider()).append('\n');
        out.append("   model: ").append(providerConfig.getModel() == null || providerConfig.getModel().isBlank()
                ? "(默认)" : providerConfig.getModel()).append('\n');
        out.append("   baseUrl: ").append(providerConfig.getBaseUrl() == null || providerConfig.getBaseUrl().isBlank()
                ? "(默认)" : providerConfig.getBaseUrl()).append('\n');
        out.append("   apiKey: ").append(maskSecret(providerConfig.getApiKey())).append('\n');
        if ("xfyun".equals(update.provider())) {
            out.append("   loraId: ").append(providerConfig.getLoraId() == null || providerConfig.getLoraId().isBlank()
                    ? "(未配置)" : providerConfig.getLoraId()).append('\n');
        }
        if (update.setDefault()) {
            out.append("   默认 provider 已设为 ").append(update.provider()).append('\n');
        }
        out.append("   立即切换: /model ").append(update.provider());
        return out.toString();
    }

    /**
     * 解析只读探索子 Agent 该用哪个客户端：配了专用模型就用专用的，否则沿用主 Agent 当前的模型。
     *
     * <p>每次派生都重新解析而不是启动时构造一次，这样 {@code /config subagent} 改完下一次
     * spawn_agent 就生效，而且用户中途 {@code /model} 换了主模型时未配置专用模型的情况也能跟上。
     * 专用客户端构造失败（Key 缺失、provider 不支持）时静默回退主模型——探索本身还能继续，
     * 比直接让 spawn_agent 报错更合理。</p>
     */
    static LlmClient resolveSubAgentClient(PaiCliConfig config, LlmClient mainClient) {
        PaiCliConfig.SubAgentConfig subAgent = config.getSubAgent();
        if (!subAgent.isConfigured()) {
            return mainClient;
        }
        LlmClient dedicated = LlmClientFactory.createExplicit(
                subAgent.getProvider(), subAgent.getModel(), subAgent.getBaseUrl(), config);
        return dedicated == null ? mainClient : dedicated;
    }

    /**
     * {@code /config subagent} —— 给 spawn_agent 的只读子 Agent 单独配模型。
     *
     * <p>不复用 {@link #parseProviderConfigUpdate}：那个方法写的是某个 provider 的默认配置，
     * 会连主 Agent 一起改。这里写的是独立的 subAgent 段，只影响子 Agent。</p>
     */
    static String handleSubAgentConfigCommand(PaiCliConfig config, List<String> args) {
        PaiCliConfig.SubAgentConfig subAgent = config.getSubAgent();
        if (args.size() == 1) {
            return describeSubAgentConfig(subAgent);
        }
        String error = applySubAgentConfig(subAgent, args);
        if (error != null) {
            return "❌ " + error + "\n" + subAgentConfigUsage();
        }
        config.save();
        if (!subAgent.isConfigured() && subAgent.getProvider() == null && subAgent.getModel() == null) {
            return "✅ 已清除子 Agent 专用模型，spawn_agent 将沿用主 Agent 当前模型\n\n"
                    + describeSubAgentConfig(subAgent);
        }
        StringBuilder out = new StringBuilder();
        out.append("✅ 已保存子 Agent 专用模型（下次 spawn_agent 生效）\n\n");
        out.append(describeSubAgentConfig(subAgent));
        if (!subAgent.isConfigured()) {
            out.append("\n\n⚠️ provider 和 model 都填了才会生效，当前仍会沿用主 Agent 模型");
        }
        return out.toString();
    }

    /**
     * 把 {@code /config subagent} 的参数应用到配置对象上，不写磁盘。
     *
     * @return 出错时返回错误说明，成功返回 null
     */
    static String applySubAgentConfig(PaiCliConfig.SubAgentConfig subAgent, List<String> args) {
        if (args.size() == 2 && ("off".equalsIgnoreCase(args.get(1)) || "reset".equalsIgnoreCase(args.get(1)))) {
            subAgent.setProvider(null);
            subAgent.setModel(null);
            subAgent.setBaseUrl(null);
            return null;
        }

        String provider = null;
        String model = null;
        String baseUrl = null;
        for (int i = 1; i < args.size(); i++) {
            String token = args.get(i);
            String key;
            String value;
            int equals = token.indexOf('=');
            if (equals > 0) {
                key = token.substring(0, equals);
                value = token.substring(equals + 1);
            } else {
                key = token;
                if (i + 1 >= args.size()) {
                    return "缺少 " + key + " 的值";
                }
                value = args.get(++i);
            }
            switch (normalizeConfigKey(key)) {
                case "provider" -> provider = value;
                case "model" -> model = value;
                case "base-url" -> baseUrl = value;
                default -> {
                    return "未知配置项: " + key;
                }
            }
        }

        if (provider == null && model == null && baseUrl == null) {
            return "至少提供一个配置项";
        }
        if (provider != null) {
            String normalized = normalizeProviderName(provider);
            if (!isSupportedProvider(normalized)) {
                return "暂不支持 provider: " + provider;
            }
            subAgent.setProvider(normalized);
        }
        if (model != null) {
            subAgent.setModel(model);
        }
        if (baseUrl != null) {
            subAgent.setBaseUrl(baseUrl.isBlank() ? null : baseUrl);
        }
        return null;
    }

    static String describeSubAgentConfig(PaiCliConfig.SubAgentConfig subAgent) {
        StringBuilder out = new StringBuilder();
        out.append("🤖 spawn_agent 只读子 Agent 模型\n\n");
        out.append("   provider : ").append(blankAsDefault(subAgent.getProvider())).append('\n');
        out.append("   model    : ").append(blankAsDefault(subAgent.getModel())).append('\n');
        out.append("   baseUrl  : ").append(blankAsDefault(subAgent.getBaseUrl())).append('\n');
        out.append("   状态     : ").append(subAgent.isConfigured()
                ? "已启用专用模型" : "未配置，沿用主 Agent 当前模型").append("\n\n");
        out.append(subAgentConfigUsage());
        return out.toString();
    }

    static String blankAsDefault(String value) {
        return value == null || value.isBlank() ? "(未配置)" : value;
    }

    static String subAgentConfigUsage() {
        return """
                用法:
                  /config subagent                                  查看当前状态
                  /config subagent --provider glm --model glm-4.5-air
                  /config subagent --base-url https://open.bigmodel.cn/api/paas/v4
                  /config subagent off                              清除，沿用主 Agent 模型

                只读探索是低难度高吞吐的任务，配一个便宜模型能明显降本。
                同一个 provider 有多条计费通道时（例如 GLM 的编程套餐端点与标准推理端点），
                用 --base-url 指定资源包实际生效的那条。""".stripTrailing();
    }

    static ProviderConfigUpdate parseProviderConfigUpdate(String payload) {
        List<String> args = splitArgs(payload);
        if (args.size() < 2 || !"provider".equalsIgnoreCase(args.get(0))) {
            return ProviderConfigUpdate.error("用法不正确");
        }

        String provider = normalizeProviderName(args.get(1));
        if (!isSupportedProvider(provider)) {
            return ProviderConfigUpdate.error("暂不支持 provider: " + args.get(1));
        }

        String apiKey = null;
        String baseUrl = null;
        String model = null;
        String loraId = null;
        boolean setDefault = false;
        for (int i = 2; i < args.size(); i++) {
            String token = args.get(i);
            if ("--default".equalsIgnoreCase(token) || "--set-default".equalsIgnoreCase(token)) {
                setDefault = true;
                continue;
            }

            String key;
            String value;
            int equals = token.indexOf('=');
            if (equals > 0) {
                key = token.substring(0, equals);
                value = token.substring(equals + 1);
            } else {
                key = token;
                if (i + 1 >= args.size()) {
                    return ProviderConfigUpdate.error("缺少 " + key + " 的值");
                }
                value = args.get(++i);
            }

            switch (normalizeConfigKey(key)) {
                case "api-key" -> apiKey = value;
                case "base-url" -> baseUrl = value;
                case "model" -> model = value;
                case "lora-id" -> loraId = value;
                default -> {
                    return ProviderConfigUpdate.error("未知配置项: " + key);
                }
            }
        }

        if (loraId != null && !"xfyun".equals(provider)) {
            return ProviderConfigUpdate.error("--lora-id 仅支持 xfyun provider");
        }

        if (apiKey == null && baseUrl == null && model == null && loraId == null && !setDefault) {
            return ProviderConfigUpdate.error("至少提供一个配置项");
        }
        return new ProviderConfigUpdate(provider, apiKey, baseUrl, model, loraId, setDefault, null);
    }

    static String providerConfigUsage() {
        return """
                用法:
                  /config provider freellmapi --base-url http://localhost:5173/v1 --api-key <key> --model auto
                  /config provider freellmapi --model qwen/qwen3-coder:free --default
                  /config provider xfyun --base-url https://maas-api.cn-huabei-1.xf-yun.com/v2 --api-key <key> --model Qwen3.6-35B-A3B --default
                  /config provider xfyun --lora-id <resourceId>
                  /config provider agnes --api-key <key> --model agnes-2.0-flash --default
                  /model freellmapi
                  /model xfyun
                  /model agnes
                """.stripTrailing();
    }

    static List<String> splitArgs(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                if (!current.isEmpty()) {
                    args.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(ch);
        }
        if (!current.isEmpty()) {
            args.add(current.toString());
        }
        return args;
    }

    static String normalizeConfigKey(String raw) {
        String key = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        while (key.startsWith("-")) {
            key = key.substring(1);
        }
        return switch (key) {
            case "apikey", "api_key", "key" -> "api-key";
            case "baseurl", "base_url", "url" -> "base-url";
            case "loraid", "lora_id", "resourceid", "resource_id" -> "lora-id";
            default -> key;
        };
    }

    static String normalizeProviderName(String raw) {
        String provider = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (provider) {
            case "stepfun", "step-fun" -> "step";
            case "moonshot", "moonshotai", "moonshot-ai" -> "kimi";
            case "free-llm-api", "free_llm_api", "freellm", "free-llm" -> "freellmapi";
            case "xfyun-maas", "xfyun_maas", "iflytek", "iflytek-maas", "iflytek_maas", "maas" -> "xfyun";
            case "agnes-ai", "agnes_ai", "sapiens", "sapiens-ai", "sapiens_ai" -> "agnes";
            default -> provider;
        };
    }

    static boolean isSupportedProvider(String provider) {
        return List.of("glm", "deepseek", "step", "kimi", "freellmapi", "xfyun", "agnes").contains(provider);
    }

    static String maskSecret(String value) {
        if (value == null || value.isBlank()) {
            return "(未配置)";
        }
        String trimmed = value.trim();
        if (trimmed.length() <= 8) {
            return "****";
        }
        return trimmed.substring(0, 4) + "..." + trimmed.substring(trimmed.length() - 4);
    }

    /**
     * /thinking 的参数归一：on / off（及全称 enabled / disabled）是开关，low / high / max 是
     * GLM-5.2 起的思考强度。空或无法识别返回 null。
     */
    static String parseThinkingLevel(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        String normalized = payload.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "on", "enabled" -> "enabled";
            case "off", "disabled" -> "disabled";
            case "low", "high", "max" -> normalized;
            default -> null;
        };
    }

    /**
     * 应用思考级别：解析 payload、写入 config 对象、当前是 GLM 时热替换客户端。
     *
     * <p>payload 为空（纯查看）或解析失败时原样返回 currentClient，不动配置。
     * 返回值与入参不同表示调用方需要替换客户端引用（Main 循环、Agent）。</p>
     *
     * <p>不落盘，由调用方 {@code config.save()}：{@code PaiCliConfig} 的配置路径是类加载期固化的
     * {@code ~/.paicli/config.json}，测试调用这里要是顺手落盘，会用一份空配置覆盖开发者的真实配置。
     * 与 {@link #applySubAgentConfig} / {@link #parseBudgetUpdate} 同一个拆法。</p>
     */
    static LlmClient applyThinkingLevel(PaiCliConfig config, LlmClient currentClient, String payload) {
        String level = parseThinkingLevel(payload);
        if (level == null) {
            return currentClient;
        }

        ensureProviderConfig(config, "glm").setThinkingLevel(level);

        if (currentClient instanceof GLMClient glm) {
            return glm.withThinkingLevel(level);
        }
        return currentClient;
    }

    /**
     * 渲染 /thinking 的查看输出（状态行 + 用法提示）。只读不写：切换已由 {@link #applyThinkingLevel}
     * 做完，payload 只用来提示无法识别的级别。
     */
    static String handleThinkingCommand(PaiCliConfig config, LlmClient currentClient, String payload) {
        GLMClient glm = currentClient instanceof GLMClient g ? g : null;
        String current = glm != null ? glm.getThinkingLevel() : null;
        String level = current != null ? current : config.getThinkingLevel("glm");
        StringBuilder out = new StringBuilder();
        if (payload != null && !payload.isBlank() && parseThinkingLevel(payload) == null) {
            out.append("⚠️ 无法识别的思考级别: ").append(payload.trim()).append("（可选 low / high / max / off）\n");
        }
        out.append("🧠 GLM 思考级别: ").append(describeThinkingLevel(level)).append('\n');
        out.append("   /thinking low  - 轻量推理（快、省）\n");
        out.append("   /thinking high - 增强推理\n");
        out.append("   /thinking max  - 深度推理（GLM-5.3 默认，适合编码等复杂任务）\n");
        out.append("   /thinking off  - 关闭思考，直接输出（GLM-5.3 不支持，按 low 发送）\n");
        if (glm == null) {
            out.append("   当前 provider 是 ").append(currentClient == null ? "?" : currentClient.getProviderName())
                    .append("，该设置切回 GLM 后生效: /model glm\n");
        } else if ("disabled".equals(level) && !glm.supportsDisablingThinking()) {
            out.append("   当前模型 ").append(glm.getModelName()).append(" 强制思考，off 实际按最低档 low 发送\n");
        } else if (level != null && List.of("low", "high", "max").contains(level) && !glm.supportsReasoningEffort()) {
            out.append("   当前模型 ").append(glm.getModelName()).append(" 不支持思考强度，只按开启思考发送\n");
        }
        return out.toString();
    }

    static String describeThinkingLevel(String level) {
        if (level == null) {
            return "默认（未设置，跟随服务端）";
        }
        return switch (level) {
            case "enabled" -> "enabled（开启，强度跟随服务端默认）";
            case "disabled" -> "disabled（关闭思考，直接输出）";
            case "low" -> "low（轻量推理）";
            case "high" -> "high（增强推理）";
            case "max" -> "max（深度推理）";
            default -> "默认（未设置，跟随服务端）";
        };
    }

    static ModelSelection resolveModelSelection(String raw) {
        String value = raw == null ? "" : raw.trim();
        String normalized = value.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "glm" -> new ModelSelection("glm", "glm-5.3", true);
            case "deepseek" -> new ModelSelection("deepseek", null, false);
            case "step", "stepfun", "step-fun" -> new ModelSelection("step", null, false);
            case "kimi", "moonshot", "moonshotai", "moonshot-ai" -> new ModelSelection("kimi", null, false);
            case "freellmapi", "free-llm-api", "free_llm_api", "freellm", "free-llm" ->
                    new ModelSelection("freellmapi", null, false);
            case "xfyun", "xfyun-maas", "xfyun_maas", "iflytek", "iflytek-maas", "iflytek_maas", "maas" ->
                    new ModelSelection("xfyun", null, false);
            case "agnes", "agnes-ai", "agnes_ai", "sapiens", "sapiens-ai", "sapiens_ai" ->
                    new ModelSelection("agnes", null, false);
            default -> {
                if (normalized.startsWith("glm-")) {
                    yield new ModelSelection("glm", value, true);
                }
                if (normalized.startsWith("deepseek")) {
                    yield new ModelSelection("deepseek", value, true);
                }
                if (normalized.startsWith("step")) {
                    yield new ModelSelection("step", value, true);
                }
                if (normalized.startsWith("kimi-") || normalized.startsWith("moonshot-")) {
                    yield new ModelSelection("kimi", value, true);
                }
                if (normalized.startsWith("agnes-")) {
                    yield new ModelSelection("agnes", value, true);
                }
                yield new ModelSelection(normalized, null, false);
            }
        };
    }

    static PaiCliConfig.ProviderConfig ensureProviderConfig(PaiCliConfig config, String provider) {
        if (config.getProviders() == null) {
            config.setProviders(new LinkedHashMap<>());
        }
        return config.getProviders().computeIfAbsent(provider, ignored -> new PaiCliConfig.ProviderConfig());
    }

    record ModelSelection(String provider, String model, boolean explicitModel) {
    }

    record ProviderConfigUpdate(String provider, String apiKey, String baseUrl, String model, String loraId,
                                boolean setDefault, String error) {
        static ProviderConfigUpdate error(String error) {
            return new ProviderConfigUpdate(null, null, null, null, null, false, error);
        }
    }
}

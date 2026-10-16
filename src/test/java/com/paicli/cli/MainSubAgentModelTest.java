package com.paicli.cli;

import com.paicli.config.PaiCliConfig;
import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 只读探索是低难度高吞吐的任务，值得单独跑一个便宜模型。
 * 这些用例守的是"配了才用、没配就沿用主模型、配坏了不能拖垮 spawn_agent"。
 */
class MainSubAgentModelTest {

    /**
     * 没配专用模型时子 Agent 沿用主 Agent 当前的客户端实例。
     */
    @Test
    void fallsBackToMainClientWhenUnconfigured() {
        PaiCliConfig config = new PaiCliConfig();
        LlmClient main = new GLMClient("main-key", "glm-5.1");

        assertSame(main, ConfigCommands.resolveSubAgentClient(config, main));
    }

    /**
     * provider 和 model 都给了才算配置过；只给一个不足以构造客户端，要继续用主模型。
     */
    @Test
    void halfConfiguredStillFallsBack() {
        PaiCliConfig config = new PaiCliConfig();
        LlmClient main = new GLMClient("main-key", "glm-5.1");

        config.getSubAgent().setProvider("glm");
        assertFalse(config.getSubAgent().isConfigured());
        assertSame(main, ConfigCommands.resolveSubAgentClient(config, main));

        config.getSubAgent().setProvider(null);
        config.getSubAgent().setModel("glm-4.5-air");
        assertFalse(config.getSubAgent().isConfigured());
        assertSame(main, ConfigCommands.resolveSubAgentClient(config, main));
    }

    /**
     * 配全了就换成专用客户端，且模型名是配置里那个而不是主 Agent 的。
     */
    @Test
    void dedicatedModelReplacesMainClient() {
        PaiCliConfig config = new PaiCliConfig();
        config.getProviders().put("glm", providerWithKey("sk-test"));
        config.getSubAgent().setProvider("glm");
        config.getSubAgent().setModel("glm-4.5-air");

        LlmClient main = new GLMClient("main-key", "glm-5.1");
        LlmClient resolved = ConfigCommands.resolveSubAgentClient(config, main);

        assertNotNull(resolved);
        assertEquals("glm-4.5-air", resolved.getModelName());
        assertEquals("glm-5.1", main.getModelName(), "主 Agent 的模型不受影响");
    }

    /**
     * 专用配置构造失败（这里是没有对应 API Key）时静默回退主模型：
     * 探索还能继续，比让 spawn_agent 直接报错更合理。
     */
    @Test
    void unusableDedicatedConfigFallsBackInsteadOfFailing() {
        PaiCliConfig config = new PaiCliConfig();
        config.getSubAgent().setProvider("kimi");
        config.getSubAgent().setModel("kimi-k2");

        LlmClient main = new GLMClient("main-key", "glm-5.1");
        assertSame(main, ConfigCommands.resolveSubAgentClient(config, main),
                "没有 kimi 的 Key 时应回退，而不是返回 null 让 spawn_agent 崩掉");
    }

    /**
     * baseUrl 单独可配：同一个 provider 可能有多条计费通道，
     * 资源包只在其中一条上生效（例如 GLM 的编程套餐端点与标准推理端点）。
     */
    @Test
    void baseUrlIsConfigurableSeparately() {
        PaiCliConfig.SubAgentConfig subAgent = new PaiCliConfig.SubAgentConfig();

        assertNull(ConfigCommands.applySubAgentConfig(subAgent, List.of(
                "subagent", "--provider", "glm", "--model", "glm-4.5-air",
                "--base-url", "https://open.bigmodel.cn/api/paas/v4")));

        assertEquals("glm", subAgent.getProvider());
        assertEquals("glm-4.5-air", subAgent.getModel());
        assertEquals("https://open.bigmodel.cn/api/paas/v4", subAgent.getBaseUrl());
        assertTrue(subAgent.isConfigured());
    }

    /**
     * off 清空三个字段，回到沿用主模型。
     */
    @Test
    void offClearsEveryField() {
        PaiCliConfig.SubAgentConfig subAgent = new PaiCliConfig.SubAgentConfig();
        subAgent.setProvider("glm");
        subAgent.setModel("glm-4.5-air");
        subAgent.setBaseUrl("https://example.invalid/v4");

        assertNull(ConfigCommands.applySubAgentConfig(subAgent, List.of("subagent", "off")));

        assertNull(subAgent.getProvider());
        assertNull(subAgent.getModel());
        assertNull(subAgent.getBaseUrl());
        assertFalse(subAgent.isConfigured());
    }

    /**
     * 错误输入给出可读提示而不是抛异常，也不能留下半改状态。
     */
    @Test
    void reportsUsageErrors() {
        PaiCliConfig.SubAgentConfig subAgent = new PaiCliConfig.SubAgentConfig();

        assertNotNull(ConfigCommands.applySubAgentConfig(subAgent, List.of("subagent")));
        assertNotNull(ConfigCommands.applySubAgentConfig(subAgent, List.of("subagent", "--model")));
        assertNotNull(ConfigCommands.applySubAgentConfig(subAgent, List.of("subagent", "--nonsense", "x")));
        assertNotNull(ConfigCommands.applySubAgentConfig(subAgent,
                List.of("subagent", "--provider", "openai", "--model", "gpt-9")));
        assertNull(subAgent.getProvider(), "provider 校验失败时不应写入任何字段");
        assertNull(subAgent.getModel());
    }

    private static PaiCliConfig.ProviderConfig providerWithKey(String apiKey) {
        PaiCliConfig.ProviderConfig provider = new PaiCliConfig.ProviderConfig();
        provider.setApiKey(apiKey);
        return provider;
    }
}

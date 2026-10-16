package com.paicli.cli;

import com.paicli.config.PaiCliConfig;
import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /thinking 命令链路：CliCommandParser 解析 → ConfigCommands.applyThinkingLevel 归一 + 写入 config 对象 + 热替换 →
 * 查看输出。注意 PaiCliConfig.CONFIG_DIR 是类加载期固化的 static final，指向真实的
 * ~/.paicli/config.json，测试不能通过改 user.home 重定向 save()——所以 applyThinkingLevel 本身不落盘
 * （save 在 Main 主循环里），这里只断言传入的 config 对象；序列化由
 * thinkingLevelSurvivesJsonRoundTrip 的临时文件往返覆盖。
 */
class ThinkingCommandTest {

    /**
     * /thinking 的三种输入形态都映射到 SWITCH_THINKING：裸命令查看、on / off 切换。
     */
    @Test
    void parsesThinkingSlashCommand() {
        assertEquals(CliCommandParser.CommandType.SWITCH_THINKING, CliCommandParser.parse("/thinking").type());
        assertNull(CliCommandParser.parse("/thinking").payload());

        assertEquals(CliCommandParser.CommandType.SWITCH_THINKING, CliCommandParser.parse("/thinking on").type());
        assertEquals("on", CliCommandParser.parse("/thinking on").payload());

        assertEquals(CliCommandParser.CommandType.SWITCH_THINKING, CliCommandParser.parse("/THINKING OFF").type());
        assertEquals("OFF", CliCommandParser.parse("/THINKING OFF").payload());
    }

    /**
     * 当前是 GLM 客户端时，applyThinkingLevel 返回热替换后的新实例：
     * 级别已应用、模型与端点不变、config 对象已更新。
     */
    @Test
    void applyThinkingLevelHotSwapsGlmClient() throws Exception {
        PaiCliConfig config = new PaiCliConfig();
        GLMClient current = new GLMClient("k", "glm-5.3", null);
        assertNull(current.getThinkingLevel());

        LlmClient after = ConfigCommands.applyThinkingLevel(config, current, "on");

        assertNotSame(current, after, "GLM 客户端必须被热替换，而不是只改配置等重启");
        GLMClient glmAfter = assertInstanceOf(GLMClient.class, after);
        assertEquals("enabled", glmAfter.getThinkingLevel());
        assertEquals("glm-5.3", glmAfter.getModelName());
        assertEquals("enabled", config.getThinkingLevel("glm"));
    }

    /**
     * thinkingLevel 字段的 JSON 序列化往返：ProviderConfig 带级别写盘再读回，
     * 级别必须无损保留。PaiCliConfig.CONFIG_DIR 是类加载期固化的 static final，
     * 测试里改 user.home 无法重定向它，所以这里直接序列化到临时文件验证往返。
     */
    @Test
    void thinkingLevelSurvivesJsonRoundTrip() throws Exception {
        Path tmp = Files.createTempFile("paicli-thinking-config", ".json");
        PaiCliConfig config = new PaiCliConfig();
        PaiCliConfig.ProviderConfig glm = new PaiCliConfig.ProviderConfig("k", null, "glm-5.3");
        glm.setThinkingLevel("disabled");
        config.getProviders().put("glm", glm);

        new com.fasterxml.jackson.databind.ObjectMapper()
                .writerWithDefaultPrettyPrinter()
                .writeValue(tmp.toFile(), config);
        PaiCliConfig reloaded = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(tmp.toFile(), PaiCliConfig.class);

        assertEquals("disabled", reloaded.getThinkingLevel("glm"),
                "thinkingLevel 必须随 config.json 序列化往返无损");
        Files.deleteIfExists(tmp);
    }

    /**
     * 非 GLM 客户端：只更新配置不替换，原客户端原样返回。
     */
    @Test
    void applyThinkingLevelOnlyUpdatesConfigForNonGlmClient() throws Exception {
        PaiCliConfig config = new PaiCliConfig();
        LlmClient deepseek = new com.paicli.llm.DeepSeekClient("k", "deepseek-v4-pro");

        LlmClient after = ConfigCommands.applyThinkingLevel(config, deepseek, "on");

        assertSame(after, deepseek);
        assertEquals("enabled", config.getThinkingLevel("glm"));
    }

    /**
     * enabled/disabled 全称与 low/high/max 三档都接受；垃圾值不动配置。
     */
    @Test
    void applyThinkingLevelAcceptsAliasesAndRejectsGarbage() throws Exception {
        PaiCliConfig config = new PaiCliConfig();
        LlmClient glm = new GLMClient("k", "glm-5.3", null);

        assertEquals("enabled", ((GLMClient) ConfigCommands.applyThinkingLevel(config, glm, "enabled")).getThinkingLevel());
        assertEquals("disabled", ((GLMClient) ConfigCommands.applyThinkingLevel(config, glm, "DISABLED")).getThinkingLevel());
        for (String effort : new String[]{"low", "high", "max"}) {
            assertEquals(effort, ((GLMClient) ConfigCommands.applyThinkingLevel(config, glm, effort)).getThinkingLevel());
            assertEquals(effort, config.getThinkingLevel("glm"));
        }

        PaiCliConfig before = new PaiCliConfig();
        assertSame(glm, ConfigCommands.applyThinkingLevel(before, glm, "medium"),
                "无法识别的级别必须原样返回客户端且不动配置");
        assertNull(before.getThinkingLevel("glm"));
    }

    /**
     * 无法识别的级别要明说，而不是默默只打印状态——medium 是从别家习惯带过来最容易敲的。
     */
    @Test
    void thinkingStatusReportsUnrecognizedLevel() throws Exception {
        String out = ConfigCommands.handleThinkingCommand(new PaiCliConfig(), new GLMClient("k", "glm-5.3", null), "medium");

        assertTrue(out.contains("无法识别") && out.contains("medium"), out);
        assertFalse(ConfigCommands.handleThinkingCommand(new PaiCliConfig(), new GLMClient("k", "glm-5.3", null), "high")
                .contains("无法识别"));
    }

    /**
     * GLM-5.3 上 off 实际按 low 发送（见 GlmThinkingLevelTest），查看输出必须讲清楚，
     * 不能让用户以为思考已经关了。
     */
    @Test
    void thinkingStatusExplainsOffFallbackOnForcedThinkingModel() throws Exception {
        String forced = ConfigCommands.handleThinkingCommand(new PaiCliConfig(),
                new GLMClient("k", "glm-5.3", null, "disabled"), null);
        assertTrue(forced.contains("强制思考，off 实际按最低档 low 发送"), forced);

        String optional = ConfigCommands.handleThinkingCommand(new PaiCliConfig(),
                new GLMClient("k", "glm-5.1", null, "disabled"), null);
        assertFalse(optional.contains("强制思考"), "能关闭思考的模型不该出现这条提示: " + optional);
    }

    /**
     * 查看输出：包含当前级别描述与用法。
     */
    @Test
    void thinkingStatusOutputShowsCurrentLevel() throws Exception {
        PaiCliConfig config = new PaiCliConfig();
        LlmClient glm = new GLMClient("k", "glm-5.3", null, "enabled");

        String out = ConfigCommands.handleThinkingCommand(config, glm, null);

        assertTrue(out.contains("enabled"), "状态输出应包含当前级别: " + out);
        assertTrue(out.contains("/thinking off"), "状态输出应提示用法: " + out);
    }

    /**
     * 非 GLM provider 查看时提示切回 GLM 后生效。
     */
    @Test
    void thinkingStatusHintsNonGlmProvider() throws Exception {
        PaiCliConfig config = new PaiCliConfig();
        LlmClient deepseek = new com.paicli.llm.DeepSeekClient("k", "deepseek-v4-pro");

        String out = ConfigCommands.handleThinkingCommand(config, deepseek, null);

        assertTrue(out.contains("deepseek"), "应指出当前 provider: " + out);
        assertTrue(out.contains("/model glm"), "应提示切回 GLM: " + out);
    }

}

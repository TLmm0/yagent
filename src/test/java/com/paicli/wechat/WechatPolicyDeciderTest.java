package com.paicli.wechat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WechatPolicyDeciderTest {
    @TempDir
    Path tempDir;

    /**
     * 微信通道默认拒绝 execute_command。
     * 微信侧没有审批面板，只能用非交互式默认拒绝策略。
     */
    @Test
    void deniesExecuteCommandByDefault() {
        WechatPolicyDecider decider = new WechatPolicyDecider(WechatPolicyConfig.forWorkspace(tempDir));
        WechatPolicyDecision decision = decider.decide("execute_command", "{\"command\":\"git status\"}");
        assertFalse(decision.allowed());
        assertTrue(decision.reason().contains("execute_command"));
    }

    /**
     * 只有精确命中白名单的命令才放行，不做前缀匹配。
     */
    @Test
    void allowsOnlyExactWhitelistedCommand() {
        WechatPolicyDecider decider = new WechatPolicyDecider(
                new WechatPolicyConfig(tempDir, List.of("git status"), List.of(), 10, 1000));
        assertTrue(decider.decide("execute_command", "{\"command\":\"git status\"}").allowed());
        assertFalse(decider.decide("execute_command", "{\"command\":\"git status && rm -rf src\"}").allowed());
    }

    /**
     * MCP 默认拒绝，只放行配置过的 server。
     */
    @Test
    void deniesMcpByDefaultAndAllowsConfiguredServer() {
        WechatPolicyDecider denied = new WechatPolicyDecider(WechatPolicyConfig.forWorkspace(tempDir));
        assertFalse(denied.decide("mcp__chrome-devtools__take_snapshot", "{}").allowed());

        WechatPolicyDecider allowed = new WechatPolicyDecider(
                new WechatPolicyConfig(tempDir, List.of(), List.of("chrome-devtools"), 10, 1000));
        assertTrue(allowed.decide("mcp__chrome-devtools__take_snapshot", "{}").allowed());
    }

    /**
     * 未明确归类的工具一律拒绝。
     * 默认拒绝：新增工具时必须显式决定它在微信通道里的待遇。
     */
    @Test
    void deniesToolsNotExplicitlyClassified() {
        WechatPolicyDecider decider = new WechatPolicyDecider(WechatPolicyConfig.forWorkspace(tempDir));
        assertFalse(decider.decide("save_memory", "{\"fact\":\"secret\"}").allowed());
        assertFalse(decider.decide("browser_connect", "{}").allowed());
    }
}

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

    /**
     * 写文件一档放行，edit_file 和 write_file 待遇相同：都靠 workspace PathGuard 兜底，不靠审批。
     * 只放行 write_file 的话，模型在微信里改已有文件只能退回整份重写。
     */
    @Test
    void allowsFileWritesInsideWorkspace() {
        WechatPolicyDecider decider = new WechatPolicyDecider(WechatPolicyConfig.forWorkspace(tempDir));
        assertTrue(decider.decide("write_file", "{\"path\":\"a.txt\",\"content\":\"x\"}").allowed());
        assertTrue(decider.decide("edit_file",
                "{\"path\":\"a.txt\",\"old_string\":\"x\",\"new_string\":\"y\"}").allowed());
    }
}

package com.paicli.context;

import com.paicli.llm.DeepSeekClient;
import com.paicli.llm.GLMClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 ContextProfile 的派生公式。
 *
 * 设计原则：没有"长 / 短模式"分档，压缩阈值按模型窗口预留最多 20k token 摘要输出。
 */
class ContextProfileTest {

    /**
     * glm-5.1 的 200K 窗口派生出的各项参数：预算 160K、压缩阈值 180K、短期记忆 90K。
     */
    @Test
    void glmDerivesParamsFrom200kWindow() {
        // 显式指定模型：默认模型已换成 1M 窗口的 glm-5.3，这里要测的是 200K 窗口的派生
        ContextProfile profile = ContextProfile.from(new GLMClient("test-key", "glm-5.1"));

        assertEquals(200_000, profile.maxContextWindow());
        assertEquals(160_000, profile.agentTokenBudget());                  // 200k × 0.8
        assertEquals(0.90, profile.compressionTriggerRatio(), 0.001);
        assertEquals(180_000, profile.compressionTriggerTokens());          // 200k - 20k
        assertEquals(90_000, profile.shortTermMemoryBudget());              // 200k × 0.45
        assertTrue(profile.mcpResourceIndexEnabled());                      // window ≥ 32k
        assertTrue(profile.promptCachingSupported());
    }

    /**
     * glm-5.2 是 1M 窗口，压缩触发点应从 180K 抬到 980K。
     * 不能沿用 200K 窗口的阈值，否则会过早触发压缩。
     */
    @Test
    void glm52DerivesParamsFromMillionWindow() {
        // 压缩阈值随模型实际窗口变化。
        ContextProfile profile = ContextProfile.from(new GLMClient("test-key", "glm-5.2", null));

        assertEquals(1_000_000, profile.maxContextWindow());
        assertEquals(980_000, profile.compressionTriggerTokens());          // 1M - 20k
        assertEquals(0.98, profile.compressionTriggerRatio(), 0.001);
        assertEquals(450_000, profile.shortTermMemoryBudget());             // 1M × 0.45
        assertEquals(5_000, profile.memoryContextTokens());                 // min(5000, 1M/200)
    }

    /**
     * DeepSeek 1M 窗口的派生参数，并核对其自动前缀缓存标识。
     */
    @Test
    void deepSeekDerivesParamsFromMillionWindow() {
        ContextProfile profile = ContextProfile.from(new DeepSeekClient("test-key"));

        assertEquals(1_000_000, profile.maxContextWindow());
        assertEquals(800_000, profile.agentTokenBudget());                  // 1M × 0.8
        assertEquals(980_000, profile.compressionTriggerTokens());          // 1M - 20k
        assertEquals(450_000, profile.shortTermMemoryBudget());             // 1M × 0.45
        assertEquals("automatic-prefix-cache", profile.promptCacheMode());
        assertTrue(profile.mcpResourceIndexEnabled());
    }

    /**
     * 任何窗口大小下压缩都可触发，没有长模式不压缩的硬开关。
     * 长上下文一样会被填满，只是慢一点。
     */
    @Test
    void compressionTriggerIsAlwaysOnRegardlessOfWindowSize() {
        // 关键：长 window 也必须可触发压缩，没有"长模式不压缩"的硬开关
        for (int window : new int[]{8_000, 32_000, 128_000, 200_000, 1_000_000}) {
            ContextProfile profile = ContextProfile.custom(window, 1_000);
            assertTrue(profile.compressionTriggerRatio() > 0,
                    "window=" + window + " 必须有正的触发率");
            assertTrue(profile.compressionTriggerTokens() > 0,
                    "window=" + window + " 必须有正的触发 token 数");
        }
    }

    /**
     * 小窗口按比例缩小摘要预留，并关闭 MCP 资源索引，避免挤占正文空间。
     */
    @Test
    void smallWindowScalesReserveAndDisablesMcpResourceIndexInjection() {
        // window < 32k 时索引注入不值当，关闭
        ContextProfile profile = ContextProfile.custom(16_000, 4_000);
        assertEquals(12_000, profile.compressionTriggerTokens());           // 16k - 16k/4
        assertEquals(0.75, profile.compressionTriggerRatio(), 0.001);
        assertFalse(profile.mcpResourceIndexEnabled());
    }

    /**
     * 自定义 profile 尊重显式指定的短期记忆预算。
     */
    @Test
    void customProfileRespectsExplicitShortTermBudget() {
        ContextProfile profile = ContextProfile.custom(128_000, 40);

        assertEquals(40, profile.shortTermMemoryBudget());
        assertEquals(108_000, profile.compressionTriggerTokens());          // 128k - 20k
    }

    /**
     * client 为 null 时回退到合理默认值，不抛异常。
     */
    @Test
    void nullClientFallsBackToReasonableDefault() {
        ContextProfile profile = ContextProfile.from(null);
        assertEquals(128_000, profile.maxContextWindow());
        assertEquals(108_000, profile.compressionTriggerTokens());
        assertFalse(profile.promptCachingSupported());
    }
}

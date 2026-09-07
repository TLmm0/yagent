package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.llm.GLMClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentBudgetTest {

    /**
     * 初始状态在预算内。
     */
    @Test
    void initiallyWithinBudget() {
        AgentBudget budget = new AgentBudget(1000, 3, 50);
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());
    }

    /**
     * 累计 token 达到预算后触发 TOKEN_BUDGET_EXCEEDED。
     */
    @Test
    void tokenBudgetExceededAfterAccumulation() {
        AgentBudget budget = new AgentBudget(100, 3, 50);
        budget.recordTokens(60, 30);
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());

        budget.recordTokens(20, 0);
        assertEquals(AgentBudget.ExitReason.TOKEN_BUDGET_EXCEEDED, budget.check());
    }

    /**
     * 连续若干轮工具调用签名完全相同时判定为停滞。
     * 这是 ReAct 主循环唯一默认生效的兜底 —— 防模型原地打转。
     */
    @Test
    void stagnationDetectedAfterRepeatedToolCalls() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        List<LlmClient.ToolCall> sameCall = List.of(
                new LlmClient.ToolCall("call_1",
                        new LlmClient.ToolCall.Function("read_file", "{\"path\":\"a.txt\"}"))
        );

        budget.recordToolCalls(sameCall);
        budget.recordToolCalls(sameCall);
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());

        budget.recordToolCalls(sameCall);
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    /**
     * 调用签名一变就重置停滞计数。
     * 避免把正常的多轮探索误判成死循环。
     */
    @Test
    void stagnationResetsWhenToolCallsDiffer() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"a.txt\"}")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"a.txt\"}")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"b.txt\"}")));
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());
    }

    /**
     * 硬轮数上限达到后触发 HARD_ITERATION_LIMIT。
     */
    @Test
    void hardIterationLimitTriggersAfterEnoughIterations() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 3);
        budget.beginIteration();
        budget.beginIteration();
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());

        budget.beginIteration();
        assertEquals(AgentBudget.ExitReason.HARD_ITERATION_LIMIT, budget.check());
    }

    /**
     * 停滞的优先级高于 token 预算。
     * 打转比超预算更值得优先报告，原因更有诊断价值。
     */
    @Test
    void stagnationTakesPrecedenceOverTokenBudget() {
        AgentBudget budget = new AgentBudget(100, 2, 50);
        budget.recordTokens(200, 0);
        budget.recordToolCalls(List.of(toolCall("x", "{}")));
        budget.recordToolCalls(List.of(toolCall("x", "{}")));
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    /**
     * 非法构造参数直接拒绝（预算非正、停滞窗口小于 2 等）。
     */
    @Test
    void invalidConstructorArgumentsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new AgentBudget(0, 3, 50));
        assertThrows(IllegalArgumentException.class, () -> new AgentBudget(100, 1, 50));
        assertThrows(IllegalArgumentException.class, () -> new AgentBudget(100, 3, 0));
    }

    /**
     * 退出原因描述里要带上相关数字，便于诊断。
     */
    @Test
    void describeExitContainsRelevantNumbers() {
        AgentBudget budget = new AgentBudget(100, 3, 50);
        budget.recordTokens(80, 40);
        String message = budget.describeExit(AgentBudget.ExitReason.TOKEN_BUDGET_EXCEEDED);
        assertTrue(message.contains("120"));
        assertTrue(message.contains("100"));
    }

    /**
     * 默认 token 预算不限制。
     * 设计取舍：长上下文 + 套餐用户不该被固定预算墙卡住。
     */
    @Test
    void defaultTokenBudgetIsUnlimited() {
        // 默认不再用 80% × window 当硬限——长上下文 + 套餐用户场景下太容易撞墙。
        // 默认死循环防护交给 stagnation；硬轮数只在用户显式配置时启用。
        AgentBudget budget = AgentBudget.fromLlmClient(new GLMClient("test-key"));

        assertEquals(Integer.MAX_VALUE, budget.tokenBudget());
    }

    /**
     * 默认轮数不限制，主退出条件交给模型自己决定。
     */
    @Test
    void defaultIterationLimitIsUnlimited() {
        String old = System.getProperty("paicli.react.hard.max.iterations");
        try {
            System.clearProperty("paicli.react.hard.max.iterations");
            AgentBudget budget = AgentBudget.fromLlmClient(new GLMClient("test-key"));

            assertEquals(AgentBudget.UNLIMITED_ITERATIONS, budget.hardMaxIterations());
            assertTrue(!budget.hasHardIterationLimit());
            for (int i = 0; i < 100; i++) {
                budget.beginIteration();
            }
            assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());
        } finally {
            if (old == null) {
                System.clearProperty("paicli.react.hard.max.iterations");
            } else {
                System.setProperty("paicli.react.hard.max.iterations", old);
            }
        }
    }

    /**
     * 可通过系统属性显式开启硬轮数上限。
     * 为无人值守或成本敏感场景准备。
     */
    @Test
    void systemPropertyCanEnableHardIterationLimit() {
        String old = System.getProperty("paicli.react.hard.max.iterations");
        try {
            System.setProperty("paicli.react.hard.max.iterations", "2");
            AgentBudget budget = AgentBudget.fromLlmClient(new GLMClient("test-key"));

            assertTrue(budget.hasHardIterationLimit());
            budget.beginIteration();
            budget.beginIteration();
            assertEquals(AgentBudget.ExitReason.HARD_ITERATION_LIMIT, budget.check());
        } finally {
            if (old == null) {
                System.clearProperty("paicli.react.hard.max.iterations");
            } else {
                System.setProperty("paicli.react.hard.max.iterations", old);
            }
        }
    }

    /**
     * 系统属性可覆盖动态计算出来的 token 预算。
     */
    @Test
    void systemPropertyCanStillOverrideDynamicTokenBudget() {
        String old = System.getProperty("paicli.react.token.budget");
        try {
            System.setProperty("paicli.react.token.budget", "12345");
            AgentBudget budget = AgentBudget.fromLlmClient(new GLMClient("test-key"));

            assertEquals(12345, budget.tokenBudget());
        } finally {
            if (old == null) {
                System.clearProperty("paicli.react.token.budget");
            } else {
                System.setProperty("paicli.react.token.budget", old);
            }
        }
    }

    /**
     * 参数只是键顺序不同就该算同一个调用。
     * 比原始字符串会让 {"path":"a","n":1} 和 {"n":1,"path":"a"} 变成两个签名，纯假阴性。
     */
    @Test
    void stagnationDetectedAcrossReorderedJsonKeys() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"a.txt\",\"n\":1}")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"n\":1, \"path\":\"a.txt\"}")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"n\":1,\"path\":\"a.txt\"}")));

        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    /**
     * 模型偶尔生成非法 JSON，此时退回原始字符串比较，不能让 Agent 循环崩掉。
     */
    @Test
    void malformedArgumentsFallBackToRawComparison() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        budget.recordToolCalls(List.of(toolCall("read_file", "{not json")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{not json")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{not json")));

        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    /**
     * 交替型循环：A→B→A→B→A→B。
     * 只比"连续相同"会完全漏掉，而模型在两个文件之间来回读是最常见的卡法。
     */
    @Test
    void stagnationDetectedForAlternatingLoop() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        for (int i = 0; i < 2; i++) {
            budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"a.txt\"}")));
            budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"b.txt\"}")));
        }
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());

        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"a.txt\"}")));
        budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"b.txt\"}")));
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    /**
     * 三步循环 A→B→C，需要 9 轮才判定（周期 3 × 窗口 3）。
     */
    @Test
    void stagnationDetectedForThreeStepLoop() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        for (int i = 0; i < 3; i++) {
            budget.recordToolCalls(List.of(toolCall("grep_code", "{\"pattern\":\"a\"}")));
            budget.recordToolCalls(List.of(toolCall("grep_code", "{\"pattern\":\"b\"}")));
            budget.recordToolCalls(List.of(toolCall("grep_code", "{\"pattern\":\"c\"}")));
        }
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    /**
     * 正常的多步骤推进不能被误杀。误报比漏报贵——用户看到的是任务莫名中断。
     */
    @Test
    void distinctToolCallsNeverTriggerStagnation() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        for (String path : List.of("a", "b", "c", "d", "e", "f", "g", "h", "i")) {
            budget.recordToolCalls(List.of(toolCall("read_file", "{\"path\":\"" + path + "\"}")));
        }
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check());
    }

    /**
     * "调用 → 解释两句 → 再调用同一个" 同样是打转。
     * 旧实现在空 toolCalls 时清空窗口，这种循环永远攒不满。
     */
    @Test
    void stagnationDetectedWhenTextTurnsInterleave() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        for (int i = 0; i < 3; i++) {
            budget.recordToolCalls(List.of(toolCall("execute_command", "{\"command\":\"ls\"}")));
            budget.recordToolCalls(List.of());
        }
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
    }

    /**
     * 首次判定停滞先提醒一次，提醒后窗口清空、状态复位；每次 run 只提醒一次，
     * 再次攒满循环节才真正收尾。
     */
    @Test
    void stagnationNudgeIsOfferedExactlyOnce() {
        AgentBudget budget = new AgentBudget(1_000_000, 2, 50);
        List<LlmClient.ToolCall> sameCall = List.of(toolCall("read_file", "{\"path\":\"a.txt\"}"));

        budget.recordToolCalls(sameCall);
        budget.recordToolCalls(sameCall);
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());

        assertTrue(budget.consumeStagnationNudge());
        assertEquals(AgentBudget.ExitReason.WITHIN_BUDGET, budget.check(),
                "提醒后应复位，给模型一次跳出循环的机会");
        assertFalse(budget.consumeStagnationNudge(), "提醒每次 run 只发一次");

        budget.recordToolCalls(sameCall);
        budget.recordToolCalls(sameCall);
        assertEquals(AgentBudget.ExitReason.STAGNATION_DETECTED, budget.check());
        assertFalse(budget.consumeStagnationNudge(), "第二次命中不再提醒，直接收尾");
    }

    /**
     * 提醒文案要带上重复轮数，并且明确要求换思路而不是禁用工具。
     */
    @Test
    void stagnationNudgeInstructionMentionsRounds() {
        AgentBudget budget = new AgentBudget(1_000_000, 3, 50);
        String instruction = budget.stagnationNudgeInstruction(3);
        assertTrue(instruction.contains("3"));
        assertTrue(instruction.contains("重复"));
    }

    private LlmClient.ToolCall toolCall(String name, String args) {
        return new LlmClient.ToolCall("call_" + name + "_" + args.hashCode(),
                new LlmClient.ToolCall.Function(name, args));
    }
}

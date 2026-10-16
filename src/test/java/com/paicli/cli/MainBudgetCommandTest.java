package com.paicli.cli;

import com.paicli.agent.AgentBudget;
import com.paicli.config.PaiCliConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /budget 把 token 预算和硬轮数上限做成可开关的运行时参数。
 *
 * 这些属性是进程全局状态，测试前后必须完整存取，否则会污染同一次 JVM 里的其他测试。
 */
class MainBudgetCommandTest {

    private static final String[] PROPS = {
            AgentBudget.PROP_TOKEN_BUDGET,
            AgentBudget.PROP_HARD_MAX_ITERATIONS,
            AgentBudget.PROP_STAGNATION_WINDOW
    };

    private final Map<String, String> saved = new LinkedHashMap<>();

    @BeforeEach
    void captureProperties() {
        for (String prop : PROPS) {
            String value = System.getProperty(prop);
            if (value != null) {
                saved.put(prop, value);
            }
            System.clearProperty(prop);
        }
    }

    @AfterEach
    void restoreProperties() {
        for (String prop : PROPS) {
            String value = saved.get(prop);
            if (value == null) {
                System.clearProperty(prop);
            } else {
                System.setProperty(prop, value);
            }
        }
        saved.clear();
    }

    /**
     * 无参是查看，不修改任何东西。
     */
    @Test
    void emptyPayloadMeansShowOnly() {
        BudgetCommands.BudgetUpdate update = BudgetCommands.parseBudgetUpdate(null);
        assertNull(update.error());
        assertNull(update.key(), "无参应该只查看");

        assertNull(BudgetCommands.parseBudgetUpdate("   ").key());
    }

    /**
     * 三个可调项都能设成正整数，且接受常见别名。
     */
    @Test
    void parsesEachBudgetKeyAndItsAliases() {
        assertEquals("tokens", BudgetCommands.parseBudgetUpdate("tokens 200000").key());
        assertEquals(200000, BudgetCommands.parseBudgetUpdate("tokens 200000").value());
        assertEquals("tokens", BudgetCommands.parseBudgetUpdate("token 200000").key());

        assertEquals("iterations", BudgetCommands.parseBudgetUpdate("iterations 30").key());
        assertEquals(30, BudgetCommands.parseBudgetUpdate("iter 30").value());

        assertEquals("stagnation", BudgetCommands.parseBudgetUpdate("stagnation 5").key());
        assertEquals(5, BudgetCommands.parseBudgetUpdate("stagnation 5").value());
    }

    /**
     * off 关掉单项，value 为 null；/budget off 关掉两个可关的项。
     */
    @Test
    void parsesOffForms() {
        BudgetCommands.BudgetUpdate single = BudgetCommands.parseBudgetUpdate("tokens off");
        assertNull(single.error());
        assertEquals("tokens", single.key());
        assertNull(single.value(), "off 用 null value 表示");

        BudgetCommands.BudgetUpdate all = BudgetCommands.parseBudgetUpdate("off");
        assertNull(all.error());
        assertEquals("off", all.key());
    }

    /**
     * 停滞检测是默认唯一的死循环防护，不能关也不能低于 2 —— 低于 2 会让
     * AgentBudget 构造器直接抛异常。
     */
    @Test
    void rejectsDisablingOrShrinkingStagnationBelowMinimum() {
        assertNotNull(BudgetCommands.parseBudgetUpdate("stagnation off").error());
        assertNotNull(BudgetCommands.parseBudgetUpdate("stagnation 1").error());
        assertNull(BudgetCommands.parseBudgetUpdate("stagnation 2").error());
    }

    /**
     * 错误输入给出可读提示而不是抛异常。
     */
    @Test
    void reportsUsageErrors() {
        assertNotNull(BudgetCommands.parseBudgetUpdate("nonsense 3").error());
        assertNotNull(BudgetCommands.parseBudgetUpdate("tokens").error());
        assertNotNull(BudgetCommands.parseBudgetUpdate("tokens abc").error());
        assertNotNull(BudgetCommands.parseBudgetUpdate("tokens 0").error());
        assertNotNull(BudgetCommands.parseBudgetUpdate("tokens -5").error());
        assertNotNull(BudgetCommands.parseBudgetUpdate("tokens 1 2").error());
        assertNotNull(BudgetCommands.parseBudgetUpdate("off extra").error());
    }

    /**
     * 应用一次修改要同时落到系统属性（AgentBudget 唯一读取来源）和配置对象（持久化用）。
     */
    @Test
    void applyWritesBothSystemPropertyAndConfig() {
        PaiCliConfig.AgentBudgetConfig stored = new PaiCliConfig.AgentBudgetConfig();

        BudgetCommands.applyBudgetUpdate(stored, BudgetCommands.parseBudgetUpdate("tokens 200000"));
        BudgetCommands.applyBudgetUpdate(stored, BudgetCommands.parseBudgetUpdate("iterations 30"));

        assertEquals("200000", System.getProperty(AgentBudget.PROP_TOKEN_BUDGET));
        assertEquals("30", System.getProperty(AgentBudget.PROP_HARD_MAX_ITERATIONS));
        assertEquals(200000, stored.getTokenBudget());
        assertEquals(30, stored.getHardMaxIterations());

        AgentBudget budget = AgentBudget.fromSystemProperties();
        assertEquals(200000, budget.tokenBudget());
        assertEquals(30, budget.hardMaxIterations());
        assertTrue(budget.hasHardIterationLimit());
    }

    /**
     * /budget off 把两项都清掉，回到"只剩停滞检测"的默认状态。
     */
    @Test
    void offRestoresUnlimitedDefaults() {
        PaiCliConfig.AgentBudgetConfig stored = new PaiCliConfig.AgentBudgetConfig();
        BudgetCommands.applyBudgetUpdate(stored, BudgetCommands.parseBudgetUpdate("tokens 200000"));
        BudgetCommands.applyBudgetUpdate(stored, BudgetCommands.parseBudgetUpdate("iterations 30"));

        BudgetCommands.applyBudgetUpdate(stored, BudgetCommands.parseBudgetUpdate("off"));

        assertNull(System.getProperty(AgentBudget.PROP_TOKEN_BUDGET));
        assertNull(System.getProperty(AgentBudget.PROP_HARD_MAX_ITERATIONS));
        assertEquals(0, stored.getTokenBudget());
        assertEquals(0, stored.getHardMaxIterations());

        AgentBudget budget = AgentBudget.fromSystemProperties();
        assertEquals(Integer.MAX_VALUE, budget.tokenBudget());
        assertFalse(budget.hasHardIterationLimit());
        assertEquals(AgentBudget.DEFAULT_STAGNATION_WINDOW, budget.stagnationWindow());
    }

    /**
     * 启动回填：config.json 里存的值补进系统属性，但命令行 -D 优先，不被覆盖。
     */
    @Test
    void startupBackfillDoesNotOverrideExplicitJvmFlag() {
        System.setProperty(AgentBudget.PROP_TOKEN_BUDGET, "111");

        PaiCliConfig config = new PaiCliConfig();
        config.getAgentBudget().setTokenBudget(999);
        config.getAgentBudget().setHardMaxIterations(30);

        BudgetCommands.applyStoredAgentBudget(config);

        assertEquals("111", System.getProperty(AgentBudget.PROP_TOKEN_BUDGET), "-D 应该赢过 config.json");
        assertEquals("30", System.getProperty(AgentBudget.PROP_HARD_MAX_ITERATIONS), "未被 -D 占用的项应回填");
    }

    /**
     * 配置里为 0 表示未启用，不该往系统属性里写 0 —— 写了会被
     * AgentBudget.readIntProperty 当成非法值退回默认，虽然结果一样但语义脏。
     */
    @Test
    void startupBackfillSkipsUnsetValues() {
        PaiCliConfig config = new PaiCliConfig();

        BudgetCommands.applyStoredAgentBudget(config);

        assertNull(System.getProperty(AgentBudget.PROP_TOKEN_BUDGET));
        assertNull(System.getProperty(AgentBudget.PROP_HARD_MAX_ITERATIONS));
        assertNull(System.getProperty(AgentBudget.PROP_STAGNATION_WINDOW));
    }

    /**
     * 状态视图读的是系统属性，也就是 AgentBudget 实际会读到的值。
     */
    @Test
    void describeReflectsLiveSystemProperties() {
        assertTrue(BudgetCommands.describeBudget().contains("未启用（不限）"));

        BudgetCommands.applyBudgetUpdate(new PaiCliConfig.AgentBudgetConfig(), BudgetCommands.parseBudgetUpdate("iterations 30"));
        String described = BudgetCommands.describeBudget();
        assertTrue(described.contains("30 轮"), described);
    }
}

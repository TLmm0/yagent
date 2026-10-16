package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.agent.AgentBudget;
import com.paicli.config.PaiCliConfig;
import java.util.List;
import java.util.Locale;

/**
 * `/budget`：Agent 安全阀参数的查看、修改与启动时回填。
 * 从 {@link Main} 拆出。
 */
final class BudgetCommands {

    private BudgetCommands() {
    }

    /**
     * 启动时把 config.json 里存的安全阀回填成系统属性。
     *
     * <p>优先级是 {@code -D} 启动参数 &gt; config.json &gt; 内置默认：命令行上已经显式给出的
     * 属性不会被覆盖，所以临时 {@code -Dpaicli.react.hard.max.iterations=5} 跑一次仍然有效。</p>
     */
    static void applyStoredAgentBudget(PaiCliConfig config) {
        PaiCliConfig.AgentBudgetConfig stored = config.getAgentBudget();
        applyStoredBudgetProperty(AgentBudget.PROP_TOKEN_BUDGET, stored.getTokenBudget());
        applyStoredBudgetProperty(AgentBudget.PROP_HARD_MAX_ITERATIONS, stored.getHardMaxIterations());
        applyStoredBudgetProperty(AgentBudget.PROP_STAGNATION_WINDOW, stored.getStagnationWindow());
    }

    static void applyStoredBudgetProperty(String property, int storedValue) {
        if (storedValue <= 0) {
            return;
        }
        String existing = System.getProperty(property);
        if (existing != null && !existing.isBlank()) {
            return;
        }
        System.setProperty(property, String.valueOf(storedValue));
    }

    /** /budget 的一次修改意图。key 为 null 表示只查看；value 为 null 表示关闭该项。 */
    record BudgetUpdate(String key, Integer value, String error) {
        static BudgetUpdate error(String message) {
            return new BudgetUpdate(null, null, message);
        }
    }

    /**
     * 解析 /budget 参数。纯函数，不碰系统属性也不落盘，便于测试。
     *
     * <p>用法：{@code /budget}（查看）、{@code /budget tokens <N|off>}、
     * {@code /budget iterations <N|off>}、{@code /budget stagnation <N>}、
     * {@code /budget off}（关掉 tokens + iterations）。</p>
     */
    static BudgetUpdate parseBudgetUpdate(String payload) {
        List<String> args = ConfigCommands.splitArgs(payload == null ? "" : payload);
        if (args.isEmpty()) {
            return new BudgetUpdate(null, null, null);
        }
        String key = args.get(0).toLowerCase(Locale.ROOT);
        if ("off".equals(key)) {
            if (args.size() > 1) {
                return BudgetUpdate.error("/budget off 不接受额外参数");
            }
            return new BudgetUpdate("off", null, null);
        }
        String normalizedKey = switch (key) {
            case "tokens", "token" -> "tokens";
            case "iterations", "iteration", "iter" -> "iterations";
            case "stagnation" -> "stagnation";
            default -> null;
        };
        if (normalizedKey == null) {
            return BudgetUpdate.error("未知配置项: " + args.get(0));
        }
        if (args.size() < 2) {
            return BudgetUpdate.error("缺少 " + normalizedKey + " 的值");
        }
        if (args.size() > 2) {
            return BudgetUpdate.error(normalizedKey + " 只接受一个值");
        }
        String rawValue = args.get(1);
        if ("off".equalsIgnoreCase(rawValue) || "none".equalsIgnoreCase(rawValue)) {
            if ("stagnation".equals(normalizedKey)) {
                return BudgetUpdate.error("停滞检测是默认唯一的死循环防护，不能关闭；最小窗口 "
                        + AgentBudget.MIN_STAGNATION_WINDOW);
            }
            return new BudgetUpdate(normalizedKey, null, null);
        }
        int value;
        try {
            value = Integer.parseInt(rawValue.trim());
        } catch (NumberFormatException e) {
            return BudgetUpdate.error(normalizedKey + " 需要正整数或 off，收到: " + rawValue);
        }
        if (value <= 0) {
            return BudgetUpdate.error(normalizedKey + " 需要正整数或 off，收到: " + rawValue);
        }
        if ("stagnation".equals(normalizedKey) && value < AgentBudget.MIN_STAGNATION_WINDOW) {
            return BudgetUpdate.error("stagnation 最小为 " + AgentBudget.MIN_STAGNATION_WINDOW);
        }
        return new BudgetUpdate(normalizedKey, value, null);
    }

    /**
     * 把一次 /budget 修改落到系统属性和内存里的配置对象上，不写磁盘。
     *
     * <p>系统属性是 {@link AgentBudget} 唯一的读取来源，而 AgentBudget 在每条任务开始时
     * 重新构造（{@code Agent.java} 主循环入口），所以改完下一条任务就生效，无需重启。</p>
     */
    static void applyBudgetUpdate(PaiCliConfig.AgentBudgetConfig budgetConfig, BudgetUpdate update) {
        switch (update.key()) {
            case "off" -> {
                System.clearProperty(AgentBudget.PROP_TOKEN_BUDGET);
                System.clearProperty(AgentBudget.PROP_HARD_MAX_ITERATIONS);
                budgetConfig.setTokenBudget(0);
                budgetConfig.setHardMaxIterations(0);
            }
            case "tokens" -> {
                setOrClearBudgetProperty(AgentBudget.PROP_TOKEN_BUDGET, update.value());
                budgetConfig.setTokenBudget(update.value() == null ? 0 : update.value());
            }
            case "iterations" -> {
                setOrClearBudgetProperty(AgentBudget.PROP_HARD_MAX_ITERATIONS, update.value());
                budgetConfig.setHardMaxIterations(update.value() == null ? 0 : update.value());
            }
            case "stagnation" -> {
                setOrClearBudgetProperty(AgentBudget.PROP_STAGNATION_WINDOW, update.value());
                budgetConfig.setStagnationWindow(update.value() == null ? 0 : update.value());
            }
            default -> throw new IllegalArgumentException("不可达的 budget key: " + update.key());
        }
    }

    static void setOrClearBudgetProperty(String property, Integer value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, String.valueOf(value));
        }
    }

    static String handleBudgetCommand(PaiCliConfig config, String payload) {
        BudgetUpdate update = parseBudgetUpdate(payload);
        if (update.error() != null) {
            return "❌ " + update.error() + "\n" + budgetUsage();
        }
        if (update.key() == null) {
            return describeBudget();
        }
        applyBudgetUpdate(config.getAgentBudget(), update);
        config.save();
        return "✅ 已更新 Agent 循环安全阀（下一条任务生效，已写入 ~/.paicli/config.json）\n\n"
                + describeBudget();
    }

    /** 渲染当前生效的安全阀状态。读的是系统属性，也就是 AgentBudget 实际会读到的值。 */
    static String describeBudget() {
        AgentBudget budget = AgentBudget.fromSystemProperties();
        StringBuilder out = new StringBuilder();
        out.append("📊 Agent 循环安全阀\n\n");
        out.append("   token 预算    : ")
                .append(budget.tokenBudget() == Integer.MAX_VALUE
                        ? "未启用（不限）"
                        : budget.tokenBudget() + "（累计 input + output）")
                .append('\n');
        out.append("   硬轮数上限    : ")
                .append(budget.hasHardIterationLimit()
                        ? budget.hardMaxIterations() + " 轮"
                        : "未启用（不限）")
                .append('\n');
        out.append("   停滞检测      : 连续 ").append(budget.stagnationWindow())
                .append(" 轮相同工具调用即判定死循环（始终生效）\n\n");
        out.append(budgetUsage());
        return out.toString();
    }

    static String budgetUsage() {
        return """
               用法:
                 /budget                    查看当前状态
                 /budget tokens <N|off>     token 预算，累计 input + output 超过 N 后收尾
                 /budget iterations <N|off> 硬轮数上限，转满 N 圈后收尾
                 /budget stagnation <N>     停滞窗口，最小 2，不能关闭
                 /budget off                关闭 token 预算和硬轮数上限

               安全阀命中后不会丢弃已完成的工作：会再调一次模型、但不给任何工具，
               让它把已做的部分整理成可交付结果。""";
    }
}

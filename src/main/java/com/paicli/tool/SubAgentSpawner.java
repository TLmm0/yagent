package com.paicli.tool;

/**
 * 派生只读子 Agent 的入口。
 *
 * <p>定义在 {@code com.paicli.tool} 而不是 {@code com.paicli.agent}，是为了避免包依赖成环：
 * agent 包已经依赖 tool 包，ToolRegistry 不能反过来直接 new SubAgent。实现由
 * {@code com.paicli.agent.ReadOnlyExplorer} 提供，在 Main 启动时注入。</p>
 */
@FunctionalInterface
public interface SubAgentSpawner {

    /**
     * 派生一个只读子 Agent 完成一次探索任务，返回它整理出的摘要。
     *
     * @param task 要查清楚的事情，由主 Agent 用自然语言描述
     * @return 子 Agent 的结论摘要；子 Agent 的中间过程（读过的文件、搜索结果）不回流
     * @throws Exception 子 Agent 执行失败时抛出，调用方负责转成给模型看的错误文本
     */
    String explore(String task) throws Exception;
}

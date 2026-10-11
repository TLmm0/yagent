package com.paicli.eval.harness;

import com.paicli.agent.Agent;
import com.paicli.config.PaiCliConfig;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClientFactory;
import com.paicli.render.StatusInfo;
import com.paicli.tool.ToolRegistry;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * 非交互地驱动一轮完整的 Agent，并把「答案」和「轨迹」一起交出来。
 *
 * <p>为什么在进程内直接 new Agent，而不是起 {@code serve --http} 打 Runtime API：
 * 评测要拿的是 {@code conversationHistory}，HTTP 那条路上只能拿到事件流，
 * 工具参数和失败信息都要再解析一遍。进程内驱动走的是同一个 ReAct 循环、
 * 同一个 ToolRegistry、同一套 PathGuard，测的东西没有变少。</p>
 *
 * <p>三个必须记住的接线细节，漏一个评测就是假的：</p>
 * <ul>
 *   <li>{@code setReturnFinalResponseWhenStreamed(true)} —— 不设的话，凡是流式输出过的轮次
 *       {@code run()} 一律返回空串，所有定位题会全灭，而且看起来像模型退化。</li>
 *   <li>{@code setProjectPath} 必须在 {@code new Agent} <b>之前</b>调用 —— Agent 构造器会读
 *       {@code toolRegistry.getProjectPath()} 去设置 MemoryManager 的作用域，顺序反了记忆会落到错的项目下。</li>
 *   <li>用裸 {@code ToolRegistry} 而不是 {@code HitlToolRegistry} —— 没有审批门，工具直接执行。
 *       PathGuard 照常生效，所以 agent 仍然被关在 projectRoot 里。</li>
 * </ul>
 *
 * <p><b>关于温度</b>：这个仓库里 {@code PaiCliConfig} 有 temperature 字段、TUI 面板会显示它，
 * 但 {@code llm/} 下没有任何 client 把它写进请求体——它是死配置。
 * 所以没法靠调温度压方差，只能靠同一题重复跑 N 次取多数。
 * 这不是保守起见，是唯一可用的手段。</p>
 */
public final class EvalHarness {

    private EvalHarness() {
    }

    /** 一次 run 的全部产物。{@code error} 非空表示这次 run 本身炸了，不计入命中也不计入未命中。 */
    public record AgentRun(String answer, Trajectory trajectory, long millis,
                           TurnMetrics metrics, String error) {
        public boolean crashed() {
            return error != null;
        }
    }

    /** 按默认配置建一个 client；没有任何可用 Key 时返回 null，由调用方决定是跳过还是失败。 */
    public static LlmClient createClient() {
        return LlmClientFactory.createFromConfig(PaiCliConfig.load());
    }

    /**
     * 跑一轮，全程静默。异常不抛出而是收进 {@link AgentRun#error}：
     * 一条题目把网络跑挂了不该让整场评测失去其余几十条的结果。
     *
     * <p>注意这里用的是无参 {@code ToolRegistry}，也就是内置的 60 秒命令超时。
     * 带超时参数的那两个构造器是包私有的，为了评测把它们放宽成 public
     * 是拿生产 API 换测试便利，不值得。修复题里 agent 自己跑 {@code verify.sh}
     * 用的就是这 60 秒；题面 {@code case.json} 里的 {@code timeoutSeconds}
     * 管的是 harness 最后那次判定运行，两者不是一回事。</p>
     */
    public static AgentRun run(LlmClient client, Path projectRoot, String prompt) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectRoot.toAbsolutePath().normalize().toString());

        RecordingRenderer renderer = new RecordingRenderer();
        Agent agent = new Agent(client, registry);
        agent.setRenderer(renderer);
        agent.setReturnFinalResponseWhenStreamed(true);

        long startNanos = System.nanoTime();
        try {
            String answer = agent.run(prompt);
            Trajectory trajectory = Trajectory.of(agent.getConversationHistory());
            return new AgentRun(answer == null ? "" : answer, trajectory, elapsedMs(startNanos),
                    metricsOf(renderer, trajectory, elapsedMs(startNanos)), null);
        } catch (RuntimeException | Error e) {
            Trajectory trajectory = Trajectory.of(agent.getConversationHistory());
            return new AgentRun("", trajectory, elapsedMs(startNanos),
                    metricsOf(renderer, trajectory, elapsedMs(startNanos)),
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 把状态栏推送和轨迹合成一条第二层指标。
     *
     * <p>耗时优先用 harness 自己量的墙钟，而不是 {@code StatusInfo.elapsedMillis}：
     * 后者是 Agent 内部从 run 开始算的，run 抛异常时最后一次推送可能停在中途。</p>
     */
    private static TurnMetrics metricsOf(RecordingRenderer renderer, Trajectory trajectory,
                                         long wallClockMillis) {
        StatusInfo status = renderer.lastStatus();
        return new TurnMetrics(
                status == null ? 0 : status.inputTokens(),
                status == null ? 0 : status.outputTokens(),
                status == null ? 0 : status.cachedInputTokens(),
                status == null ? null : status.estimatedCost(),
                wallClockMillis,
                renderer.contextPeakTokens(),
                renderer.contextWindow(),
                trajectory.assistantRounds(),
                trajectory.callCount(),
                trajectory.toolErrors(),
                trajectory.stagnationNudges(),
                trajectory.safetyValveFinalizations(),
                trajectory.roundsBeforeFirstWorkingTool());
    }

    private static long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}

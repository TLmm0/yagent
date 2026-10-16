package com.paicli.cli;

import com.paicli.llm.AccountBalance;
import com.paicli.llm.LlmClient;
import com.paicli.util.AnsiStyle;
import java.io.PrintStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * `/balance` 与每轮结束后的剩余额度提示。
 * 从 {@link Main} 拆出。
 */
final class QuotaReporter {

    private QuotaReporter() {
    }

    /** 关掉每轮结束的余量提示：{@code -Dpaicli.quota.after.turn=false} 或同名环境变量。 */
    static final String QUOTA_AFTER_TURN_PROPERTY = "paicli.quota.after.turn";

    static final String QUOTA_AFTER_TURN_ENV = "PAICLI_QUOTA_AFTER_TURN";

    /**
     * 每轮任务结束后打一行余量。
     *
     * <p><b>只在一轮任务结束时查一次，不是每次 LLM 调用。</b>一个 ReAct 任务可能转二十轮，
     * 那样会多出二十次 HTTP，延迟和限流都不划算。</p>
     *
     * <p>查不到就完全静默——provider 不支持（Anthropic）、网络抖动、接口变形都属于这一类。
     * 这是一行附带信息，不该因为它失败就在每轮结尾刷一条红色错误。</p>
     */
    static void printRemainingQuota(PrintStream ui, LlmClient llmClient) {
        if (llmClient == null || !quotaAfterTurnEnabled()) {
            return;
        }
        try {
            // 硬上限 2 秒：这是用户等着回到提示符的路径，而 BalanceHttp 自己的超时是按
            // /balance 命令（用户主动等结果）定的 10 秒。接口挂住时不能让每一轮都白等那么久。
            AccountBalance balance = CompletableFuture
                    .supplyAsync(llmClient::queryBalance, QUOTA_PROBE_EXECUTOR)
                    .get(2, TimeUnit.SECONDS);
            if (!balance.available()) {
                return;
            }
            ui.println(AnsiStyle.subtle("  ⛽ " + balance.summary()));
        } catch (InterruptedException e) {
            // 只有真的被中断才需要把标志还回去，否则会污染后续的等待
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // 超时 / 执行失败一律静默。这是一行附带信息，不该在每轮结尾刷红字，
            // 也不必记日志——queryBalance 内部已经吞过一层了。
        }
    }

    /** 余量探测专用的守护线程池：一个就够，避免每轮 new Thread。 */
    static final ExecutorService QUOTA_PROBE_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "paicli-quota-probe");
                thread.setDaemon(true);
                return thread;
            });

    static boolean quotaAfterTurnEnabled() {
        String configured = System.getProperty(QUOTA_AFTER_TURN_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(QUOTA_AFTER_TURN_ENV);
        }
        return configured == null || configured.isBlank() || !"false".equalsIgnoreCase(configured.trim());
    }

    /**
     * {@code /balance}：查当前 provider 的账户余额或用量配额。
     *
     * <p>各家能给的量不一样，这里如实分档显示而不是统一说成"余额"：
     * DeepSeek / Kimi / StepFun 给金额，智谱只给配额（套餐制下不存在余额这个量），
     * Anthropic 等没有公开接口。把配额显示成金额是骗人，把"不支持"显示成"查询失败"
     * 会让用户以为是自己配错了。</p>
     */
    static String handleBalanceCommand(LlmClient llmClient) {
        if (llmClient == null) {
            return AnsiStyle.error("当前没有可用的 LLM 客户端");
        }
        AccountBalance balance = llmClient.queryBalance();
        String header = "💰 " + balance.provider() + " / " + llmClient.getModelName();
        StringBuilder sb = new StringBuilder(AnsiStyle.section(header)).append('\n');
        switch (balance.kind()) {
            case AMOUNT -> sb.append("  余额: ").append(balance.summary());
            // 配额和金额分开措辞：套餐用户看到"余额"会以为能查到钱，反而困惑。
            case QUOTA -> sb.append("  ").append(balance.summary())
                    .append("（该 provider 为套餐制，只提供配额，不提供金额）");
            case UNSUPPORTED -> sb.append("  ").append(balance.summary())
                    .append("\n  ").append(AnsiStyle.subtle("这不是错误——去 provider 控制台看用量"));
            case ERROR -> sb.append("  ").append(AnsiStyle.error(balance.summary()));
        }
        if (!balance.detail().isBlank()) {
            sb.append('\n').append(balance.detail());
        }
        return sb.toString();
    }
}

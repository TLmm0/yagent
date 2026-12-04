package com.paicli.cli;

import com.paicli.runtime.CancellationContext;
import com.paicli.runtime.CancellationToken;
import org.jline.terminal.Terminal;
import org.jline.terminal.Attributes;
import org.jline.utils.NonBlockingReader;
import java.io.PrintStream;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 任务执行期间的取消：ESC 优雅取消、等待工作线程收尾、丢弃残留输入。
 * 从 {@link Main} 拆出。
 */
final class CancelSupport {

    private CancelSupport() {
    }

    /** ESC 之后等工作线程真正停下的上限。等不到就作废这一轮，旧线程之后的写入一律丢弃。 */
    static final Duration CANCEL_WAIT = Duration.ofSeconds(3);

    /** 超过这么久还没停才提示「正在等待」；多数取消几毫秒就结束，不必多打一行。 */
    static final Duration CANCEL_WAIT_NOTICE_AFTER = Duration.ofMillis(500);

    static String runWithCancelSupport(Terminal terminal, PrintStream out, Callable<String> task) {
        return runWithCancelSupport(terminal, out, task, () -> { });
    }

    /**
     * @param onAbandon ESC 之后等不到工作线程停下时调用：作废这一轮，并把对话历史收拾成能继续用的样子
     */
    static String runWithCancelSupport(Terminal terminal, PrintStream out, Callable<String> task,
                                       Runnable onAbandon) {
        CancellationToken token = CancellationContext.startRun();
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "paicli-agent-runner");
            thread.setDaemon(true);
            return thread;
        });
        Future<String> future = executor.submit(task);
        // 进入 raw mode 监听 ESC：raw mode 关 ICANON / ECHO / IEXTEN 但保留 ISIG，所以 Ctrl+C 仍能终止 yagent。
        Attributes original = null;
        try {
            if (terminal != null) {
                try {
                    original = terminal.enterRawMode();
                } catch (Exception ignored) {
                    // raw mode 进入失败（非交互终端等），降级为不监听 ESC，靠 Ctrl+C 退出。
                }
            }
            while (!future.isDone()) {
                if (original != null && readEscCancel(terminal)) {
                    token.cancel();
                    future.cancel(true);
                    executor.shutdownNow();
                    // 先等工作线程真正停下再回提示符：它可能还要往对话历史里写最后几笔，
                    // 提示符一出来用户就能发下一句，两边同时写同一份历史会把顺序写乱。
                    boolean stopped = awaitStopped(executor, CANCEL_WAIT, CANCEL_WAIT_NOTICE_AFTER, out);
                    // 等待期间没人读终端，用户以为 ESC 没生效又连按的那几下会留在输入缓冲里，
                    // 下一个任务一开始就会读到它，刚开始就被取消。
                    discardPendingInput(terminal);
                    if (stopped) {
                        return "⏹️ 已取消当前任务。";
                    }
                    onAbandon.run();
                    return "⏹️ 已取消当前任务。还没停下的操作会在后台结束，它的结果不再写进对话。";
                }
                try {
                    return future.get(150, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException ignored) {
                    // 继续监听 ESC
                }
            }
            return future.get();
        } catch (CancellationException e) {
            return "⏹️ 已取消当前任务。";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            token.cancel();
            future.cancel(true);
            // 主线程自己被中断，没法再等工作线程，直接作废这一轮。
            onAbandon.run();
            return "⏹️ 已取消当前任务。";
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            String message = cause == null || cause.getMessage() == null ? "未知错误" : cause.getMessage();
            return "❌ 执行失败: " + message;
        } finally {
            if (terminal != null && original != null) {
                try {
                    terminal.setAttributes(original);
                } catch (Exception ignored) {
                }
            }
            CancellationContext.clear(token);
            executor.shutdownNow();
        }
    }

    /** 丢掉终端里已经敲下、还没被读走的按键。和任务运行期间丢弃非 ESC 输入是同一个约定。 */
    static void discardPendingInput(Terminal terminal) {
        if (terminal == null) {
            return;
        }
        try {
            NonBlockingReader reader = terminal.reader();
            while (true) {
                int next = reader.read(1);
                if (next == NonBlockingReader.READ_EXPIRED || next < 0) {
                    return;
                }
            }
        } catch (Exception ignored) {
            // best-effort：丢不掉也不能影响取消本身。
        }
    }

    /**
     * 等 executor 里的任务真正结束。超过 noticeAfter 还没结束就打一行提示，免得用户以为 ESC 没生效又连按。
     *
     * @return maxWait 内结束返回 true
     */
    static boolean awaitStopped(ExecutorService executor, Duration maxWait, Duration noticeAfter, PrintStream out) {
        long maxMillis = Math.max(0, maxWait.toMillis());
        long noticeMillis = Math.min(Math.max(0, noticeAfter.toMillis()), maxMillis);
        try {
            if (executor.awaitTermination(noticeMillis, TimeUnit.MILLISECONDS)) {
                return true;
            }
            if (out != null) {
                out.println("⏳ 正在等待当前操作停止（最多 " + maxWait.toSeconds() + " 秒）…");
            }
            return executor.awaitTermination(maxMillis - noticeMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 任务运行期间监听 ESC 按键。raw mode 下 ESC 字节是 0x1b（27）。
     *
     * 关键陷阱：方向键 / Home / End 等由 ESC + 控制序列组成（如 ESC[A），不能误判为单 ESC 取消。
     * 复用 {@link #readInputBurst} + {@link #classifyEscapeSequence}：
     * - STANDALONE_ESC（孤立的 ESC）→ 用户取消
     * - CONTROL_SEQUENCE / BRACKETED_PASTE / OTHER → 丢弃，不取消
     */
    static boolean readEscCancel(Terminal terminal) {
        if (terminal == null) {
            return false;
        }
        try {
            NonBlockingReader reader = terminal.reader();
            int next = reader.read(50);
            if (next == NonBlockingReader.READ_EXPIRED || next < 0) {
                return false;
            }
            String escTail = next == 27 ? TerminalInput.readInputBurst(terminal, 80, 20, 120) : null;
            if (next != 27) {
                // 非 ESC 输入，drain 这一轮残余字节避免堆积，但不触发取消。
                while (true) {
                    int more = reader.read(1);
                    if (more == NonBlockingReader.READ_EXPIRED || more < 0) {
                        break;
                    }
                }
            }
            return decideEscCancel(next, escTail);
        } catch (Exception ignored) {
            // 监听是 best-effort；失败不能影响任务执行。
            return false;
        }
    }

    /**
     * ESC 取消判断的纯函数版（不依赖终端 IO，便于单测）。
     *
     * @param firstByte ESC=27 触发判断；其他字节直接返回 false
     * @param escTail  紧跟 ESC 之后的字节序列（不含 ESC 本身）；null / 空 → 单 ESC 取消
     */
    static boolean decideEscCancel(int firstByte, String escTail) {
        if (firstByte != 27) {
            return false;
        }
        return TerminalInput.classifyEscapeSequence(escTail) == TerminalInput.EscapeSequenceType.STANDALONE_ESC;
    }
}

package com.paicli.cli;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ESC 之后先等工作线程真正停下，再回提示符。
 * 不等的话，用户马上发下一句时旧线程可能还在往对话历史里写最后几笔，两边会把历史顺序写乱。
 */
class MainCancelWaitTest {

    @Test
    void returnsAsSoonAsAnInterruptibleWorkerStops() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.submit(() -> {
            started.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                // 响应中断，立刻退出
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        executor.shutdownNow();
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        boolean stopped = CancelSupport.awaitStopped(executor, Duration.ofSeconds(3), Duration.ofMillis(500),
                new PrintStream(output, true, StandardCharsets.UTF_8));

        assertTrue(stopped);
        assertEquals("", output.toString(StandardCharsets.UTF_8), "很快就停下的不该打等待提示");
    }

    @Test
    void givesUpAndSaysSoWhenTheWorkerIgnoresTheInterrupt() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.submit(() -> {
            started.countDown();
            while (true) {
                try {
                    if (release.await(10, TimeUnit.SECONDS)) {
                        return;
                    }
                } catch (InterruptedException ignored) {
                    // 模拟卡在网络读取上：中断拉不出来
                }
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        executor.shutdownNow();
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        boolean stopped = CancelSupport.awaitStopped(executor, Duration.ofMillis(300), Duration.ofMillis(100),
                new PrintStream(output, true, StandardCharsets.UTF_8));

        assertFalse(stopped, "超过上限就不再等，交给作废逻辑收拾");
        assertTrue(output.toString(StandardCharsets.UTF_8).contains("正在等待当前操作停止"));
        release.countDown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }

    /**
     * 等待期间又按的 ESC 不能留到下一个任务。
     * 用户看取消没立刻生效会再按一下；等待时没人读终端，这一下会留在输入缓冲里，
     * 下一个任务一开始读到它就被取消了。复现脚本里实际撞到过。
     */
    @Test
    void discardsEscPressedAgainWhileWaitingForTheWorker() throws Exception {
        java.io.PipedOutputStream keyboard = new java.io.PipedOutputStream();
        org.jline.terminal.Terminal terminal = org.jline.terminal.TerminalBuilder.builder()
                .system(false).type("dumb")
                .streams(new java.io.PipedInputStream(keyboard), java.io.OutputStream.nullOutputStream())
                .build();
        CountDownLatch testDone = new CountDownLatch(1);
        // 管道的写入线程一死，读端就报「Write end dead」，所以按键线程活到测试结束。
        Thread presser = new Thread(() -> {
            try {
                Thread.sleep(200);
                keyboard.write(27);
                keyboard.flush();
                Thread.sleep(600);
                keyboard.write(27);
                keyboard.flush();
                testDone.await();
            } catch (Exception ignored) {
                // 测试结束时管道关闭
            }
        });
        presser.setDaemon(true);
        presser.start();
        java.util.concurrent.Callable<String> slowToStop = () -> {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
            while (System.nanoTime() < until) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                    // 模拟卡在网络读取上：中断拉不出来，但 1.5 秒后自己结束
                }
            }
            return "finished";
        };

        try {
            String result = CancelSupport.runWithCancelSupport(terminal,
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), slowToStop, () -> { });

            assertEquals("⏹️ 已取消当前任务。", result);
            assertEquals(org.jline.utils.NonBlockingReader.READ_EXPIRED, terminal.reader().read(200),
                    "等待期间多按的 ESC 应当被丢掉，不能留给下一个任务");
        } finally {
            testDone.countDown();
            terminal.close();
        }
    }
}

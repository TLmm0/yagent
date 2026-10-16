package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.harness.BetterHarnessOptions;
import com.paicli.harness.BetterHarnessRunner;
import com.paicli.llm.LlmClient;
import com.paicli.render.Renderer;
import com.paicli.skill.SkillRegistry;
import com.paicli.util.TerminalMarkdownRenderer;
import org.jline.terminal.Terminal;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/**
 * `/better-harness`：审查当前项目，跑的过程中可以按 ESC 取消。
 * 从 {@link Main} 拆出。
 */
final class BetterHarnessCommand {

    private BetterHarnessCommand() {
    }

    /**
     * @param onFinish 无论成功、失败还是取消都会调用，用来把状态栏切回 idle
     */
    static void run(String payload,
                    Terminal terminal,
                    Renderer renderer,
                    PrintStream ui,
                    LlmClient llmClient,
                    Agent reactAgent,
                    SkillRegistry skillRegistry,
                    Runnable onStart,
                    Runnable onFinish) {
        BetterHarnessOptions.ParseResult parsed =
                BetterHarnessOptions.parse(payload);
        if (!parsed.valid()) {
            ui.println("❌ " + parsed.error() + "\n");
            return;
        }
        ui.println("🔎 Better Harness 开始审查当前项目\n");
        onStart.run();
        boolean activityPanel = renderer.supportsActivityPanel();
        if (activityPanel) {
            renderer.beginActivity(
                    "Better Harness",
                    "正在准备审计 · 按 ESC 可取消",
                    true);
        } else {
            ui.println("⏳ 0/5 · 正在准备审计 · 按 ESC 可取消");
        }
        AtomicReference<BetterHarnessRunner.RunResult> resultRef =
                new AtomicReference<>();
        String runStatus;
        try {
            BetterHarnessRunner runner = new BetterHarnessRunner(
                    llmClient,
                    Path.of(reactAgent.getToolRegistry().getProjectPath()),
                    reactAgent.getConversationLedger(),
                    skillRegistry);
            runStatus = CancelSupport.runWithCancelSupport(
                    terminal,
                    ui,
                    () -> {
                        resultRef.set(runner.run(
                                parsed.options(),
                                event -> {
                                    String progress =
                                            formatBetterHarnessProgress(event);
                                    if (activityPanel) {
                                        renderer.updateActivity(
                                                event.message(),
                                                event.completed(),
                                                event.total());
                                    } else {
                                        ui.println("⏳ " + progress);
                                    }
                                }));
                        return "";
                    });
        } finally {
            if (activityPanel) {
                renderer.endActivity();
            }
            onFinish.run();
        }
        BetterHarnessRunner.RunResult result = resultRef.get();
        if (result == null) {
            ui.println(runStatus == null || runStatus.isBlank()
                    ? "❌ Better Harness 未生成报告\n"
                    : runStatus + "\n");
            return;
        }
        ui.print(renderBetterHarnessMarkdown(
                result.reportMarkdown(),
                renderer.terminalColumns()));
        ui.println();
        if (result.durable()) {
            ui.println("✅ " + result.findingCount() + " 个 findings");
            ui.println("   Markdown: " + result.reportMarkdownPath());
            ui.println("   HTML: " + result.reportHtmlPath());
            ui.println("   JSON: " + result.findingsJsonPath());
            ui.println();
        }
    }

    static String formatBetterHarnessProgress(BetterHarnessRunner.ProgressEvent event) {
        if (event == null) {
            return "0/0 · 等待进度";
        }
        return event.completed() + "/" + event.total() + " · " + event.message();
    }

    static String renderBetterHarnessMarkdown(String markdown, int terminalColumns) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        return TerminalMarkdownRenderer.render(markdown, terminalColumns);
    }
}

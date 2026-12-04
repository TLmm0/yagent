package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.config.PaiCliConfig;
import com.paicli.history.ConversationLedger;
import com.paicli.hook.HookRunner;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClientFactory;
import com.paicli.runtime.api.RuntimeApiServer;
import com.paicli.runtime.api.RuntimeThreadStore;
import com.paicli.skill.SkillRuntime;
import com.paicli.tool.ToolRegistry;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * 非交互入口：`serve --http` 的 Runtime API 与 headless 任务。
 * 从 {@link Main} 拆出。
 */
final class ServeMode {

    private ServeMode() {
    }

    static boolean isRuntimeServeCommand(String[] args) {
        return args != null
                && args.length >= 1
                && "serve".equalsIgnoreCase(args[0])
                && java.util.Arrays.stream(args).anyMatch("--http"::equalsIgnoreCase);
    }

    static void startRuntimeApiAndBlock(String[] args) {
        PaiCliConfig config = PaiCliConfig.load();
        LlmClient client = LlmClientFactory.createFromConfig(config);
        if (client == null) {
            System.err.println("❌ 错误: 未找到可用的 API Key");
            System.exit(1);
        }
        int port = parseServePort(args, 8080);
        try {
            RuntimeThreadStore store = new RuntimeThreadStore(RuntimeThreadStore.defaultDbPath());
            RuntimeApiServer server = new RuntimeApiServer(
                    store,
                    (prompt, workspace) -> runHeadlessTask(prompt, client, workspace),
                    port,
                    RuntimeApiServer.configuredApiKey());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.close();
                store.close();
            }, "paicli-runtime-api-shutdown"));
            server.start();
            System.out.println("✅ yagent Runtime API 已启动: http://127.0.0.1:" + server.port());
            System.out.println("   认证: Authorization: Bearer <PAICLI_RUNTIME_API_KEY>");
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("❌ Runtime API 启动失败: " + e.getMessage());
            System.exit(1);
        }
    }

    static int parseServePort(String[] args, int defaultPort) {
        if (args == null) {
            return defaultPort;
        }
        for (int i = 0; i < args.length - 1; i++) {
            if ("--port".equalsIgnoreCase(args[i])) {
                try {
                    return Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException ignored) {
                    return defaultPort;
                }
            }
        }
        return defaultPort;
    }

    static String runHeadlessTask(String prompt, LlmClient llmClient) {
        return createHeadlessAgent(llmClient).run(prompt);
    }

    /** Runtime API：每个 thread 有自己的工作目录，项目根限定、命令沙箱、PAI.md、项目记忆都跟着它走 */
    static String runHeadlessTask(String prompt, LlmClient llmClient, Path workspace) {
        return createHeadlessAgent(llmClient, workspace).run(prompt);
    }

    static Agent createHeadlessAgent(LlmClient llmClient) {
        return createHeadlessAgent(llmClient, Path.of(".").toAbsolutePath().normalize());
    }

    static Agent createHeadlessAgent(LlmClient llmClient, Path workspace) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(workspace.toString());
        // 和交互式同一套 hook 配置；没有终端，提示写日志
        registry.setHooks(HookRunner.load(Path.of(System.getProperty("user.home")), workspace));
        Agent agent = new Agent(llmClient, registry);
        SkillRuntime.load(Path.of(System.getProperty("user.home")), workspace).attachTo(agent, registry);
        try {
            agent.setConversationLedger(ConversationLedger.openDefault(
                    Path.of(System.getProperty("user.home"))));
        } catch (IOException ignored) {
            // A background task should still run if its audit directory is temporarily unavailable.
        }
        // 无人值守调用方（Runtime API / 后台任务）只有 run() 的返回值可用：交互模式靠 renderer
        // 已经把答案打到屏幕上，所以流式输出后默认返回空串，这里必须显式要回最终答案。
        agent.setReturnFinalResponseWhenStreamed(true);
        return agent;
    }
}

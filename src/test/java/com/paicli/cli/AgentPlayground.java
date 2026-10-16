package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.browser.BrowserGuard;
import com.paicli.browser.BrowserSession;
import com.paicli.browser.SensitivePagePolicy;
import com.paicli.config.PaiCliConfig;
import com.paicli.history.ConversationLedger;
import com.paicli.hitl.HitlToolRegistry;
import com.paicli.hitl.SwitchableHitlHandler;
import com.paicli.hitl.TerminalHitlHandler;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClientFactory;
import com.paicli.mcp.McpServerManager;
import com.paicli.memory.MemoryEntry;
import com.paicli.memory.TokenBudget;
import com.paicli.skill.SkillBuiltinExtractor;
import com.paicli.skill.SkillContextBuffer;
import com.paicli.skill.SkillRegistry;
import com.paicli.skill.SkillStateStore;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

/**
 * 对话调试台 —— 自己一句句敲，全程可打断点。
 *
 * <p>装配方式和 {@link Main} 的交互主循环逐项对齐：同一个 provider、同一个
 * {@link HitlToolRegistry}、同一套 MCP server、同一份 skill 索引、同一个会话账本，
 * 只少了一个需要 TTY 的 Renderer。
 *
 * <h2>为什么是 main() 而不是 @Test</h2>
 * IntelliJ 的 <b>JUnit 测试 Console 是只读的</b>，没法往里打字；只有 Application
 * 运行配置的 Console 能接收 stdin。断点、单步、变量查看在两者里完全一样，所以交互入口
 * 放在这里，写死脚本重放的入口留在 {@link AgentPlaygroundTest}。
 *
 * <h2>在 IntelliJ 里怎么用</h2>
 * <ol>
 *   <li>在想看的地方打断点（比如 {@code Agent.java} 的 ReAct 主循环）；</li>
 *   <li>点 {@code main} 左边的绿色 ▶ → Debug；</li>
 *   <li>在 Console 里敲你的话，回车发送；</li>
 *   <li>{@code exit} / {@code quit} 或 Ctrl+D 结束。</li>
 * </ol>
 *
 * <h2>记忆活多久</h2>
 * <ul>
 *   <li><b>对话历史</b> —— 只活在这一次运行里。同一次运行内多轮共享同一个 Agent，
 *       第二句记得第一句；重新运行就是新 JVM、新 Agent，等同于关掉 CLI 再开。</li>
 *   <li><b>长期记忆</b> —— {@code ~/.paicli/memory/long_term_memory.json}，
 *       跨进程留存，和平时跑 CLI 是同一个文件。启动时会打印当前有几条。</li>
 *   <li><b>项目记忆</b> —— 每轮由 {@code ProjectMemoryLoader} 注入 {@code PAI.md}。</li>
 * </ul>
 *
 * <h2>和交互形态仍然不同的两点</h2>
 * <ul>
 *   <li><b>没有斜杠命令</b>。真实主循环先过 {@code CliCommandParser}，这里直接进 Agent，
 *       所以输入 {@code /plan}、{@code /save} 只会被当成普通文本发给模型。</li>
 *   <li><b>HITL 默认关闭</b>，等价于刚启动还没执行 {@code /approve} 的状态：危险工具直接放行
 *       （仍受 PathGuard 限制在项目根内）。想调审批面板就把
 *       {@code hitlHandler.setEnabled(true)}，它同样从 Console 读输入。</li>
 * </ul>
 *
 * <p><b>会真的花钱、会真的联网。</b>它在 {@code src/test/java} 下，不进发布产物，
 * 也不会被任何 {@code mvn test} 捡起来。
 */
public final class AgentPlayground {

    private AgentPlayground() {}

    public static void main(String[] args) throws Exception {
        Session session = open();
        BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        banner("输入你的对话，回车发送；exit / quit 或 Ctrl+D 结束");

        try {
            int turn = 0;
            // 命令行参数直接当第一轮，省得每次手敲：AgentPlayground "帮我看看 X"
            if (args != null && args.length > 0) {
                String joined = String.join(" ", args).trim();
                if (!joined.isEmpty()) {
                    runTurn(session, ++turn, joined);
                }
            }
            while (true) {
                System.out.print("\n> ");
                System.out.flush();
                String line = stdin.readLine();
                if (line == null) {
                    System.out.println("\n(stdin 已关闭，结束会话)");
                    break;
                }
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                if (line.equalsIgnoreCase("exit") || line.equalsIgnoreCase("quit")) {
                    break;
                }
                runTurn(session, ++turn, line);
            }
            printMemoryStatus(session);
        } finally {
            session.close();
        }
    }

    static String runTurn(Session session, int turn, String prompt) {
        TokenBudget budget = session.budget();
        int inputBefore = budget.getTotalInputTokens();
        int outputBefore = budget.getTotalOutputTokens();
        int cachedBefore = budget.getTotalCachedInputTokens();

        banner("turn " + turn + " ▸ " + prompt);
        long startedAt = System.currentTimeMillis();
        String answer = session.agent().run(prompt);   // ← 断点打这行，F7 进 ReAct 主循环
        long elapsedMs = System.currentTimeMillis() - startedAt;

        System.out.println(answer);
        System.out.printf(
                "%n[turn %d] %.1fs | in %d | out %d | cache %d | 历史 %d 条 | ctx≈%d%n",
                turn,
                elapsedMs / 1000.0,
                budget.getTotalInputTokens() - inputBefore,
                budget.getTotalOutputTokens() - outputBefore,
                budget.getTotalCachedInputTokens() - cachedBefore,
                session.agent().getConversationHistory().size(),
                budget.getTotalInputTokens());
        return answer;
    }

    /**
     * 调试台专用保险丝：ReAct 主循环默认不限轮数（{@code AgentBudget.fromLlmClient}
     * 把 hard.max.iterations 和 token.budget 都设成无限），正式 CLI 有人盯着无所谓，
     * 调试时模型打转能把 token 包烧穿。这里兜一个 10 轮上限。
     *
     * <p>命中后不是硬中断：Agent 会追加一条收尾指令、不带工具再问一次模型，
     * 打印「⚠️ 执行预算已触发，正在整理部分结果」并返回已有的部分结果。
     *
     * <p>要放开就显式传参，下面只在没配时才填默认值：
     * <pre>{@code
     * -Dpaicli.react.hard.max.iterations=30   # 放宽轮数
     * -Dpaicli.react.token.budget=200000      # 另一条兜底：按累计 token 截断
     * }</pre>
     */
    private static final String DEBUG_MAX_ITERATIONS = "10";

    /** 以下装配顺序对照 Main 的交互主循环，逐项等价。返回 null 表示没有可用的 API Key。 */
    static Session open() {
        defaultProperty("paicli.react.hard.max.iterations", DEBUG_MAX_ITERATIONS);

        PaiCliConfig config = PaiCliConfig.load();
        LlmClient llmClient = LlmClientFactory.createFromConfig(config);
        if (llmClient == null) {
            return null;
        }

        Path home = Path.of(System.getProperty("user.home"));
        Path projectRoot = Path.of("").toAbsolutePath().normalize();

        SwitchableHitlHandler hitlHandler = new SwitchableHitlHandler(new TerminalHitlHandler(false));
        HitlToolRegistry toolRegistry = new HitlToolRegistry(hitlHandler);
        toolRegistry.setProjectPath(projectRoot.toString());
        toolRegistry.setBrowserGuard(new BrowserGuard(new BrowserSession(), new SensitivePagePolicy()));

        McpServerManager mcpServerManager = new McpServerManager(toolRegistry, projectRoot);
        try {
            mcpServerManager.loadConfiguredServers();
            mcpServerManager.startAll(System.out, CliBootstrap.mcpStartupWait());
        } catch (Exception e) {
            System.out.println("⚠️ MCP 初始化失败（其余部分照常跑）: " + e.getMessage());
        }

        SkillRegistry skillRegistry = loadSkills(home);
        SkillContextBuffer skillContextBuffer = new SkillContextBuffer();
        toolRegistry.setSkillRegistry(skillRegistry);
        toolRegistry.setSkillContextBuffer(skillContextBuffer);

        Agent agent = new Agent(llmClient, toolRegistry);
        agent.setConversationLedger(openLedger(home));
        agent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
        agent.setSkillRegistry(skillRegistry);
        agent.setSkillContextBuffer(skillContextBuffer);
        agent.setHitlEnabledSupplier(hitlHandler::isEnabled);
        // 没有 Renderer 接住流式输出时，run() 默认返回空串——无人值守入口必须显式要回最终答案。
        agent.setReturnFinalResponseWhenStreamed(true);

        banner("provider=" + llmClient.getProviderName() + " model=" + llmClient.getModelName());
        banner(agent.getMemoryManager().getContextProfile().summary());
        banner("ReAct 单轮硬上限: " + System.getProperty("paicli.react.hard.max.iterations")
                + " 轮（调试保险丝，正式 CLI 不限轮数）");
        printLongTermMemory(agent);
        return new Session(agent, mcpServerManager);
    }

    record Session(Agent agent, McpServerManager mcpServerManager) {
        TokenBudget budget() {
            return agent.getMemoryManager().getTokenBudget();
        }

        void close() {
            mcpServerManager.close();
        }
    }

    /** 只在调用方没显式配置时才填默认值，不覆盖 -D 传进来的。 */
    private static void defaultProperty(String key, String value) {
        String existing = System.getProperty(key);
        if (existing == null || existing.isBlank()) {
            System.setProperty(key, value);
        }
    }

    /** 账本落在 ~/.paicli 下，写不进去也不该挡住调试——和 Main 的处理一致。 */
    private static ConversationLedger openLedger(Path home) {
        try {
            return ConversationLedger.openDefault(home);
        } catch (IOException e) {
            System.out.println("⚠️ 会话账本初始化失败，本次不记账: " + e.getMessage());
            return ConversationLedger.disabled();
        }
    }

    private static SkillRegistry loadSkills(Path home) {
        Path skillsCacheDir = home.resolve(".paicli/skills-cache");
        try {
            new SkillBuiltinExtractor(skillsCacheDir).extractAll();
        } catch (Exception e) {
            System.out.println("⚠️ 内置 skill 解压失败: " + e.getMessage());
        }
        SkillRegistry skillRegistry = new SkillRegistry(
                skillsCacheDir,
                home.resolve(".paicli/skills"),
                Path.of(".paicli/skills").toAbsolutePath(),
                new SkillStateStore(home.resolve(".paicli/skills.json")));
        skillRegistry.reload();
        return skillRegistry;
    }

    /** 长期记忆是跨进程的，跑之前先看看这次带了什么进来。 */
    private static void printLongTermMemory(Agent agent) {
        List<MemoryEntry> facts = agent.getMemoryManager().listLongTerm();
        banner("长期记忆 " + facts.size() + " 条（~/.paicli/memory/long_term_memory.json）");
        for (MemoryEntry fact : facts) {
            System.out.println("  - [" + fact.getMetadata().getOrDefault("scope", "global") + "] "
                    + fact.getContent());
        }
    }

    static void printMemoryStatus(Session session) {
        banner("记忆状态");
        System.out.println(session.agent().getMemoryManager().getSystemStatus());
    }

    static void banner(String text) {
        System.out.println();
        System.out.println("──────── " + text + " ────────");
    }
}

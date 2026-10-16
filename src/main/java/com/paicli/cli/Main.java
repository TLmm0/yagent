package com.paicli.cli;

import com.paicli.config.PaiCliConfig;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClientFactory;
import com.paicli.wechat.WechatCommandMain;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.IOException;

/**
 * PaiCLI v16.1.0 - Terminal-First Agent IDE
 * 支持 ReAct（含 /plan 计划模式）、只读探索子 Agent、Memory、HITL、并行工具调用、多模型切换、MCP、CDP 会话复用
 * 第 15 期新增：Skill 系统（三层加载 + load_skill 工具 + SkillContextBuffer 注入）、内置 web-access skill
 * 第 16 期新增：TUI 界面（Lanterna 3）、文件树浏览、代码高亮、对话历史可视化、配置管理面板
 * 第 16.1 期形态修正：抽出 Renderer 接口 + 三个实现（inline/lanterna/plain），默认形态切换为 inline 流式 TUI（Claude Code 风格）
 *   - inline 流式：prompt 下方 inline 状态区、行内可折叠工具块、行内 git diff、单字符 HITL 提示、命令 palette
 *   - lanterna：保留 phase-16 全屏窗口（向后兼容 PAICLI_TUI=true）
 *   - plain：纯 println 兜底
 * HITL 增强：路径围栏（PathGuard）、命令快速拒绝（CommandGuard）、操作审计链（AuditLog）—— 见 com.paicli.policy
 *
 * 这里只做入口分流：wechat / serve --http / 交互式 CLI。交互式会话的组装和主循环在 {@link InteractiveSession}，
 * 各斜杠命令的实现在同包的 *Commands 类里。
 */
public class Main {

    public static void main(String[] args) {
        CliBootstrap.configureAwtForCli();
        if (WechatCommandMain.isWechatCommand(args)) {
            CliBootstrap.configureLogging();
            int code = WechatCommandMain.run(args);
            if (code != 0) {
                System.exit(code);
            }
            return;
        }
        if (ServeMode.isRuntimeServeCommand(args)) {
            CliBootstrap.configureLogging();
            ServeMode.startRuntimeApiAndBlock(args);
            return;
        }

        CliBootstrap.configureLogging();

        PaiCliConfig config = PaiCliConfig.load();
        BudgetCommands.applyStoredAgentBudget(config);
        LlmClient llmClient = LlmClientFactory.createFromConfig(config);
        if (llmClient == null) {
            System.err.println("❌ 错误: 未找到可用的 API Key");
            System.err.println("请在 .env 文件中添加 GLM_API_KEY、DEEPSEEK_API_KEY、STEP_API_KEY、KIMI_API_KEY、FREELLMAPI_API_KEY、XFYUN_MAAS_API_KEY、AGNES_API_KEY 或 ANTHROPIC_API_KEY");
            System.exit(1);
        }

        try (Terminal terminal = TerminalBuilder.builder().system(true).dumb(true).build()) {
            InteractiveSession.run(terminal, config, llmClient);
        } catch (IOException e) {
            System.err.println("❌ 终端初始化失败: " + e.getMessage());
            System.exit(1);
        }
    }
}

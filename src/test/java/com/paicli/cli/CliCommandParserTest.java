package com.paicli.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliCommandParserTest {

    /**
     * 裸 /plan 只切换到 Plan 模式，不带任务。
     * 场景：用户先切模式，下一轮再输入目标。
     */
    @Test
    void parsesPlanSlashCommandWithoutPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/plan");

        assertEquals(CliCommandParser.CommandType.SWITCH_PLAN, command.type());
        assertNull(command.payload());
    }

    /**
     * /plan 后面跟目标时，目标进 payload 直接开跑。
     * 场景：/plan 创建一个 demo 项目 —— 切模式与派活一步完成。
     */
    @Test
    void parsesPlanSlashCommandWithPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/plan 创建一个 demo 项目");

        assertEquals(CliCommandParser.CommandType.SWITCH_PLAN, command.type());
        assertEquals("创建一个 demo 项目", command.payload());
    }

    /**
     * /init 触发生成项目记忆 PAI.md。
     * 场景：新仓库首次初始化，无参数。
     */
    @Test
    void parsesInitProjectMemoryCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/init");

        assertEquals(CliCommandParser.CommandType.INIT_PROJECT_MEMORY, command.type());
        assertNull(command.payload());
    }

    /**
     * /init --force 把 --force 原样带进 payload，由上层决定是否覆盖已有 PAI.md。
     * 场景：PAI.md 已存在时强制重写。
     */
    @Test
    void parsesInitProjectMemoryForceCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/init --force");

        assertEquals(CliCommandParser.CommandType.INIT_PROJECT_MEMORY, command.type());
        assertEquals("--force", command.payload());
    }

    /**
     * /model 后跟具体模型名时，模型名进 payload 而不是被当成 provider。
     * 场景：/model step-custom-model —— 解析层不认识这个名字也必须原样透传。
     */
    @Test
    void parsesConcreteModelNameAsSwitchModelPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/model step-custom-model");

        assertEquals(CliCommandParser.CommandType.SWITCH_MODEL, command.type());
        assertEquals("step-custom-model", command.payload());
    }

    /**
     * 模型名 → (provider, model) 的归一规则总表，覆盖三类输入。
     * 场景一：具体模型名 → 推断出 provider，explicitModel=true（step-custom-model、glm-4v-plus、kimi-k2.6、agnes-2.0-flash）。
     * 场景二：裸 provider 名 → model 为 null，explicitModel=false，让工厂用默认模型（step）。
     * 场景三：provider 别名 → 归一到标准名（moonshot→kimi、free-llm-api→freellmapi、maas→xfyun）。
     * 另外钉住 glm 这个特例：裸 glm 会补成默认的 glm-5.3 且 explicitModel=true。
     */
    @Test
    void resolvesConcreteModelNameToProviderAndModel() {
        ConfigCommands.ModelSelection step = ConfigCommands.resolveModelSelection("step-custom-model");
        assertEquals("step", step.provider());
        assertEquals("step-custom-model", step.model());
        assertEquals(true, step.explicitModel());

        ConfigCommands.ModelSelection glm = ConfigCommands.resolveModelSelection("glm-4v-plus");
        assertEquals("glm", glm.provider());
        assertEquals("glm-4v-plus", glm.model());

        ConfigCommands.ModelSelection provider = ConfigCommands.resolveModelSelection("step");
        assertEquals("step", provider.provider());
        assertNull(provider.model());
        assertEquals(false, provider.explicitModel());

        ConfigCommands.ModelSelection defaultGlm = ConfigCommands.resolveModelSelection("glm");
        assertEquals("glm", defaultGlm.provider());
        assertEquals("glm-5.3", defaultGlm.model());
        assertEquals(true, defaultGlm.explicitModel());

        ConfigCommands.ModelSelection explicitGlm = ConfigCommands.resolveModelSelection("glm-5.3");
        assertEquals("glm", explicitGlm.provider());
        assertEquals("glm-5.3", explicitGlm.model());
        assertEquals(true, explicitGlm.explicitModel());

        ConfigCommands.ModelSelection kimi = ConfigCommands.resolveModelSelection("kimi-k2.6");
        assertEquals("kimi", kimi.provider());
        assertEquals("kimi-k2.6", kimi.model());
        assertEquals(true, kimi.explicitModel());

        ConfigCommands.ModelSelection moonshot = ConfigCommands.resolveModelSelection("moonshot");
        assertEquals("kimi", moonshot.provider());
        assertNull(moonshot.model());
        assertEquals(false, moonshot.explicitModel());

        ConfigCommands.ModelSelection freeLlmApi = ConfigCommands.resolveModelSelection("free-llm-api");
        assertEquals("freellmapi", freeLlmApi.provider());
        assertNull(freeLlmApi.model());
        assertEquals(false, freeLlmApi.explicitModel());

        ConfigCommands.ModelSelection xfyun = ConfigCommands.resolveModelSelection("maas");
        assertEquals("xfyun", xfyun.provider());
        assertNull(xfyun.model());
        assertEquals(false, xfyun.explicitModel());

        ConfigCommands.ModelSelection agnes = ConfigCommands.resolveModelSelection("agnes-2.0-flash");
        assertEquals("agnes", agnes.provider());
        assertEquals("agnes-2.0-flash", agnes.model());
        assertEquals(true, agnes.explicitModel());
    }

    /**
     * /config 只负责把整串参数原样交给下层，自己不解析选项。
     * 场景：/config provider freellmapi --base-url ... --model ... 的分工边界。
     */
    @Test
    void parsesConfigProviderPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse(
                "/config provider freellmapi --base-url http://localhost:5173/v1 --model auto");

        assertEquals(CliCommandParser.CommandType.CONFIG, command.type());
        assertEquals("provider freellmapi --base-url http://localhost:5173/v1 --model auto", command.payload());
    }

    /**
     * provider 配置串的完整解析：base-url / api-key / model / --default 四类选项。
     * 场景：free-llm-api 这个别名同时要被归一成 freellmapi。
     */
    @Test
    void parsesProviderConfigUpdate() {
        ConfigCommands.ProviderConfigUpdate update = ConfigCommands.parseProviderConfigUpdate(
                "provider free-llm-api --base-url http://localhost:5173/v1 --api-key sk-test --model auto --default");

        assertNull(update.error());
        assertEquals("freellmapi", update.provider());
        assertEquals("http://localhost:5173/v1", update.baseUrl());
        assertEquals("sk-test", update.apiKey());
        assertEquals("auto", update.model());
        assertEquals(true, update.setDefault());
    }

    /**
     * /budget 走 CLI 层，不回退给 Agent；带参和不带参都要认。
     */
    @Test
    void parsesBudgetCommand() {
        assertEquals(CliCommandParser.CommandType.BUDGET, CliCommandParser.parse("/budget").type());
        assertNull(CliCommandParser.parse("/budget").payload());

        CliCommandParser.ParsedCommand withArgs = CliCommandParser.parse("/budget tokens 200000");
        assertEquals(CliCommandParser.CommandType.BUDGET, withArgs.type());
        assertEquals("tokens 200000", withArgs.payload());

        assertEquals(CliCommandParser.CommandType.BUDGET, CliCommandParser.parse("/BUDGET off").type());
    }

    /**
     * xfyun 特有的 --lora-id 选项要被解析出来（作为 HTTP header lora_id 发出）。
     * 场景：讯飞 MaaS 微调模型配置。
     */
    @Test
    void parsesXfyunProviderConfigUpdate() {
        ConfigCommands.ProviderConfigUpdate update = ConfigCommands.parseProviderConfigUpdate(
                "provider xfyun --base-url https://maas-api.cn-huabei-1.xf-yun.com/v2 --api-key sk-test --model Qwen3.6-35B-A3B --lora-id 0 --default");

        assertNull(update.error());
        assertEquals("xfyun", update.provider());
        assertEquals("https://maas-api.cn-huabei-1.xf-yun.com/v2", update.baseUrl());
        assertEquals("sk-test", update.apiKey());
        assertEquals("Qwen3.6-35B-A3B", update.model());
        assertEquals("0", update.loraId());
        assertEquals(true, update.setDefault());
    }

    /**
     * agnes-ai 别名归一成 agnes，其余选项照常解析。
     * 场景：Agnes AI provider 配置。
     */
    @Test
    void parsesAgnesProviderConfigUpdate() {
        ConfigCommands.ProviderConfigUpdate update = ConfigCommands.parseProviderConfigUpdate(
                "provider agnes-ai --base-url https://apihub.agnes-ai.com/v1 --api-key sk-test --model agnes-2.0-flash --default");

        assertNull(update.error());
        assertEquals("agnes", update.provider());
        assertEquals("https://apihub.agnes-ai.com/v1", update.baseUrl());
        assertEquals("sk-test", update.apiKey());
        assertEquals("agnes-2.0-flash", update.model());
        assertEquals(true, update.setDefault());
    }

    /**
     * 回显用户输入前必须把 --api-key 的值打码。
     * 场景：/config 里带明文 key，日志与 transcript 都不能泄漏。
     */
    @Test
    void redactsApiKeyInSubmittedInput() {
        String redacted = TerminalInput.redactSensitiveInput(
                "/config provider freellmapi --api-key sk-secret --model auto");

        assertEquals("/config provider freellmapi --api-key *** --model auto", redacted);
    }

    /**
     * /clear → CLEAR。清空对话历史与短期记忆。
     */
    @Test
    void parsesClearSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/clear");

        assertEquals(CliCommandParser.CommandType.CLEAR, command.type());
        assertNull(command.payload());
    }

    /**
     * /resume → RESUME，不带参数表示「列出可回放的会话」。
     */
    @Test
    void parsesResumeSlashCommandWithoutPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/resume");

        assertEquals(CliCommandParser.CommandType.RESUME, command.type());
        assertNull(command.payload());
    }

    /**
     * /resume &lt;ID 前缀&gt; → RESUME + payload。前缀原样传下去，解析层不做匹配。
     */
    @Test
    void parsesResumeSlashCommandWithSessionPrefix() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/resume  session-178929 ");

        assertEquals(CliCommandParser.CommandType.RESUME, command.type());
        assertEquals("session-178929", command.payload());
    }

    /**
     * /compact → COMPACT。手动触发对话历史压缩。
     */
    @Test
    void parsesCompactSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/compact");

        assertEquals(CliCommandParser.CommandType.COMPACT, command.type());
        assertNull(command.payload());
    }

    /**
     * /export → EXPORT。导出当前会话。
     */
    @Test
    void parsesExportSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/export");

        assertEquals(CliCommandParser.CommandType.EXPORT, command.type());
        assertNull(command.payload());
    }

    /**
     * 裸 /better-harness → BETTER_HARNESS，无参数。
     */
    @Test
    void parsesBetterHarnessSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/better-harness");

        assertEquals(CliCommandParser.CommandType.BETTER_HARNESS, command.type());
        assertNull(command.payload());
    }

    /**
     * /better-harness 的参数原样进 payload。
     * 场景：/better-harness quick --inline。
     */
    @Test
    void parsesBetterHarnessOptions() {
        CliCommandParser.ParsedCommand command =
                CliCommandParser.parse("/better-harness quick --inline");

        assertEquals(CliCommandParser.CommandType.BETTER_HARNESS, command.type());
        assertEquals("quick --inline", command.payload());
    }

    /**
     * 裸 /wechat 默认补成 start，而不是留空。
     * 场景：省略子命令时的默认动作。
     */
    @Test
    void parsesWechatSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/wechat");

        assertEquals(CliCommandParser.CommandType.WECHAT, command.type());
        assertEquals("start", command.payload());
    }

    /**
     * /wechat 带子命令时按原文透传。
     * 场景：/wechat status。
     */
    @Test
    void parsesWechatSlashCommandWithPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/wechat status");

        assertEquals(CliCommandParser.CommandType.WECHAT, command.type());
        assertEquals("status", command.payload());
    }

    /**
     * /export 不接受参数：带参数时判为 UNKNOWN_COMMAND 而不是静默忽略。
     * 场景：用户误以为能指定导出路径（/export ./session.md）——宁可报错也不能假装成功。
     */
    @Test
    void exportSlashCommandDoesNotAcceptIgnoredArguments() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/export ./session.md");

        assertEquals(CliCommandParser.CommandType.UNKNOWN_COMMAND, command.type());
        assertEquals("/export ./session.md", command.payload());
    }

    /**
     * /history clear → HISTORY_CLEAR。清空 LineReader 的输入历史。
     */
    @Test
    void parsesHistoryClearSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/history clear");

        assertEquals(CliCommandParser.CommandType.HISTORY_CLEAR, command.type());
        assertNull(command.payload());
    }

    /**
     * /exit → EXIT。退出交互循环。
     */
    @Test
    void parsesExitSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/exit");

        assertEquals(CliCommandParser.CommandType.EXIT, command.type());
        assertNull(command.payload());
    }

    /**
     * 裸 /memory → MEMORY_STATUS，展示记忆概况。
     */
    @Test
    void parsesMemorySlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/memory");

        assertEquals(CliCommandParser.CommandType.MEMORY_STATUS, command.type());
        assertNull(command.payload());
    }

    /**
     * /memory clear → MEMORY_CLEAR。
     */
    @Test
    void parsesMemoryClearSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/memory clear");

        assertEquals(CliCommandParser.CommandType.MEMORY_CLEAR, command.type());
        assertNull(command.payload());
    }

    /**
     * /memory list → MEMORY_LIST。
     */
    @Test
    void parsesMemoryListSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/memory list");

        assertEquals(CliCommandParser.CommandType.MEMORY_LIST, command.type());
        assertNull(command.payload());
    }

    /**
     * /memory search 后面整串作为查询词，含空格也不截断。
     * 场景：/memory search Chrome 登录态。
     */
    @Test
    void parsesMemorySearchSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/memory search Chrome 登录态");

        assertEquals(CliCommandParser.CommandType.MEMORY_SEARCH, command.type());
        assertEquals("Chrome 登录态", command.payload());
    }

    /**
     * /memory delete 后跟记忆 id。
     * 场景：/memory delete fact-abcd1234。
     */
    @Test
    void parsesMemoryDeleteSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/memory delete fact-abcd1234");

        assertEquals(CliCommandParser.CommandType.MEMORY_DELETE, command.type());
        assertEquals("fact-abcd1234", command.payload());
    }

    /**
     * /save 后跟要保存的事实原文。
     */
    @Test
    void parsesSaveSlashCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/save 记住这个事实");

        assertEquals(CliCommandParser.CommandType.MEMORY_SAVE, command.type());
        assertEquals("记住这个事实", command.payload());
    }

    /**
     * 裸 /save 也是合法的（payload 为 null），由上层提示补内容。
     */
    @Test
    void parsesSaveWithoutPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/save");

        assertEquals(CliCommandParser.CommandType.MEMORY_SAVE, command.type());
        assertNull(command.payload());
    }

    /**
     * 不以 / 开头的普通输入判为 NONE，原样交给 Agent。
     * 场景：帮我读取 pom.xml。
     */
    @Test
    void keepsNormalInputAsNone() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("帮我读取 pom.xml");

        assertEquals(CliCommandParser.CommandType.NONE, command.type());
        assertNull(command.payload());
    }

    /**
     * 未识别的 /xxx 判为 UNKNOWN_COMMAND 并原样保留输入。
     * 关键约定：未知斜杠命令在 CLI 层直接报错，不回退给 Agent 当自然语言处理。
     */
    @Test
    void parsesUnknownSlashCommandAsUnknownCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/unknown");

        assertEquals(CliCommandParser.CommandType.UNKNOWN_COMMAND, command.type());
        assertEquals("/unknown", command.payload());
    }



    /**
     * /hitl on 开启人工审批。
     */
    @Test
    void parsesHitlOnCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/hitl on");

        assertEquals(CliCommandParser.CommandType.SWITCH_HITL, command.type());
        assertEquals("on", command.payload());
    }

    /**
     * /hitl off 关闭人工审批。
     */
    @Test
    void parsesHitlOffCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/hitl off");

        assertEquals(CliCommandParser.CommandType.SWITCH_HITL, command.type());
        assertEquals("off", command.payload());
    }

    /**
     * 裸 /hitl 查询当前审批开关状态（payload 为 null）。
     */
    @Test
    void parsesHitlStatusCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/hitl");

        assertEquals(CliCommandParser.CommandType.SWITCH_HITL, command.type());
        assertNull(command.payload());
    }

    /**
     * /policy → POLICY_STATUS，查看当前策略配置。
     */
    @Test
    void parsesPolicyStatusCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/policy");

        assertEquals(CliCommandParser.CommandType.POLICY_STATUS, command.type());
        assertNull(command.payload());
    }

    /**
     * /hooks → HOOKS，列出启动时加载的 hook；补全和 palette 里也要能看到它。
     */
    @Test
    void parsesHooksCommand() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/hooks");

        assertEquals(CliCommandParser.CommandType.HOOKS, command.type());
        assertNull(command.payload());
        assertTrue(SlashCommandCatalog.slashCommandHints().stream()
                .anyMatch(hint -> hint.display().equals("/hooks")));
    }

    /**
     * 裸 /audit 用默认条数查看审计日志。
     */
    @Test
    void parsesAuditTailWithoutPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/audit");

        assertEquals(CliCommandParser.CommandType.AUDIT_TAIL, command.type());
        assertNull(command.payload());
    }

    /**
     * /audit 20 指定查看条数。
     */
    @Test
    void parsesAuditTailWithPayload() {
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/audit 20");

        assertEquals(CliCommandParser.CommandType.AUDIT_TAIL, command.type());
        assertEquals("20", command.payload());
    }

    /**
     * 快照相关命令的集合校验。
     * 场景：裸 /snapshot 默认补 list；/snapshot status 查状态；/restore 2 是另一个命令类型 RESTORE_SNAPSHOT。
     */
    @Test
    void parsesSnapshotCommands() {
        assertEquals(CliCommandParser.CommandType.SNAPSHOT, CliCommandParser.parse("/snapshot").type());
        assertEquals("list", CliCommandParser.parse("/snapshot").payload());
        assertEquals(CliCommandParser.CommandType.SNAPSHOT, CliCommandParser.parse("/snapshot status").type());
        assertEquals("status", CliCommandParser.parse("/snapshot status").payload());
        assertEquals(CliCommandParser.CommandType.RESTORE_SNAPSHOT, CliCommandParser.parse("/restore 2").type());
        assertEquals("2", CliCommandParser.parse("/restore 2").payload());
    }

    /**
     * MCP 全部子命令映射到各自的 CommandType，并带出 server 名。
     * 场景：list / restart / logs / disable / enable / resources / prompts 七个子命令。
     */
    @Test
    void parsesMcpCommands() {
        assertEquals(CliCommandParser.CommandType.MCP_LIST, CliCommandParser.parse("/mcp").type());
        assertEquals(CliCommandParser.CommandType.MCP_RESTART, CliCommandParser.parse("/mcp restart filesystem").type());
        assertEquals("filesystem", CliCommandParser.parse("/mcp restart filesystem").payload());
        assertEquals(CliCommandParser.CommandType.MCP_LOGS, CliCommandParser.parse("/mcp logs filesystem").type());
        assertEquals(CliCommandParser.CommandType.MCP_DISABLE, CliCommandParser.parse("/mcp disable filesystem").type());
        assertEquals(CliCommandParser.CommandType.MCP_ENABLE, CliCommandParser.parse("/mcp enable filesystem").type());
        assertEquals(CliCommandParser.CommandType.MCP_RESOURCES, CliCommandParser.parse("/mcp resources filesystem").type());
        assertEquals("filesystem", CliCommandParser.parse("/mcp resources filesystem").payload());
        assertEquals(CliCommandParser.CommandType.MCP_PROMPTS, CliCommandParser.parse("/mcp prompts filesystem").type());
        assertEquals("filesystem", CliCommandParser.parse("/mcp prompts filesystem").payload());
    }

    /**
     * 浏览器子命令统一走 BROWSER 类型，子命令与参数留在 payload 里。
     * 场景：裸 /browser 默认补 status；connect 可带端口号（connect 9333）。
     */
    @Test
    void parsesBrowserCommands() {
        assertEquals(CliCommandParser.CommandType.BROWSER, CliCommandParser.parse("/browser").type());
        assertEquals("status", CliCommandParser.parse("/browser").payload());
        assertEquals(CliCommandParser.CommandType.BROWSER, CliCommandParser.parse("/browser status").type());
        assertEquals("status", CliCommandParser.parse("/browser status").payload());
        assertEquals("connect", CliCommandParser.parse("/browser connect").payload());
        assertEquals("connect 9333", CliCommandParser.parse("/browser connect 9333").payload());
        assertEquals("disconnect", CliCommandParser.parse("/browser disconnect").payload());
        assertEquals("tabs", CliCommandParser.parse("/browser tabs").payload());
    }

    /**
     * 后台任务子命令统一走 TASK 类型，payload 保留完整子命令串。
     * 场景：裸 /task 默认补 list；add / cancel / log 带参数。
     */
    @Test
    void parsesTaskCommands() {
        assertEquals(CliCommandParser.CommandType.TASK, CliCommandParser.parse("/task").type());
        assertEquals("list", CliCommandParser.parse("/task").payload());
        assertEquals("add 重构模块", CliCommandParser.parse("/task add 重构模块").payload());
        assertEquals("cancel task_123", CliCommandParser.parse("/task cancel task_123").payload());
        assertEquals("log task_123", CliCommandParser.parse("/task log task_123").payload());
    }

    /**
     * 取消当前任务：/cancel 和不带斜杠的 cancel 都要认。
     * 场景：任务跑起来后光标在等输入，用户可能不加斜杠直接敲。
     */
    @Test
    void parsesCancelCommand() {
        assertEquals(CliCommandParser.CommandType.CANCEL, CliCommandParser.parse("/cancel").type());
        assertEquals(CliCommandParser.CommandType.CANCEL, CliCommandParser.parse("cancel").type());
    }

    /**
     * 裸 /skill 和 /skill list 都映射到 SKILL_LIST。
     */
    @Test
    void parsesSkillListCommand() {
        assertEquals(CliCommandParser.CommandType.SKILL_LIST, CliCommandParser.parse("/skill").type());
        assertEquals(CliCommandParser.CommandType.SKILL_LIST, CliCommandParser.parse("/skill list").type());
    }

    /**
     * /skill reload → SKILL_RELOAD，重新扫描三级 skill 目录。
     */
    @Test
    void parsesSkillReloadCommand() {
        assertEquals(CliCommandParser.CommandType.SKILL_RELOAD, CliCommandParser.parse("/skill reload").type());
    }

    /**
     * /skill show <name> 带出 skill 名。
     */
    @Test
    void parsesSkillShowCommand() {
        CliCommandParser.ParsedCommand cmd = CliCommandParser.parse("/skill show web-access");
        assertEquals(CliCommandParser.CommandType.SKILL_SHOW, cmd.type());
        assertEquals("web-access", cmd.payload());
    }

    /**
     * /skill on|off <name> 分别映射到 SKILL_ON / SKILL_OFF，并带出 skill 名。
     */
    @Test
    void parsesSkillOnOffCommands() {
        CliCommandParser.ParsedCommand on = CliCommandParser.parse("/skill on web-access");
        assertEquals(CliCommandParser.CommandType.SKILL_ON, on.type());
        assertEquals("web-access", on.payload());

        CliCommandParser.ParsedCommand off = CliCommandParser.parse("/skill off verbose-debug");
        assertEquals(CliCommandParser.CommandType.SKILL_OFF, off.type());
        assertEquals("verbose-debug", off.payload());
    }

    /**
     * /balance 与别名 /quota 都要能解析。漏了 parse 这一处，命令能补全但一敲就报"未识别"。
     */
    @org.junit.jupiter.api.Test
    void parsesBalanceCommandAndItsAlias() {
        org.junit.jupiter.api.Assertions.assertEquals(
                CliCommandParser.CommandType.BALANCE,
                CliCommandParser.parse("/balance").type());
        org.junit.jupiter.api.Assertions.assertEquals(
                CliCommandParser.CommandType.BALANCE,
                CliCommandParser.parse("/quota").type());
        org.junit.jupiter.api.Assertions.assertEquals(
                CliCommandParser.CommandType.BALANCE,
                CliCommandParser.parse("  /BALANCE  ").type(),
                "大小写和空白要归一");
    }
}

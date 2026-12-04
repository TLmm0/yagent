# PAI.md

## Commands

- 构建：`mvn clean package` 默认跳过测试，优先产出可手工验收 jar。
- 常规回归：`mvn test -Pquick`；TUI 相关跑 `mvn test -Pphase16-smoke`。
- 针对性测试：`mvn test -Dtest=XxxTest -DskipTests=false`。
- OpenSpec 规格校验：`OPENSPEC_TELEMETRY=0 openspec validate --all --strict --no-interactive`；不代替代码测试。配置与规格在 `openspec/`。
- 工作流入口：交互式 `/openspec`、`/superpowers` 查看阶段帮助，支持 `/opsx:propose <任务>`、`/superpowers debug <任务>` 等；命令路由必须保留 SubmittedInput 原文，提示扩展只进入 ExpandedInput。

## What This Is

yagent 是面向商业使用的 Java Agent CLI 产品，对标 Claude Code；两条执行路径是 ReAct 主 Agent（默认）和只读探索子 Agent（模型调 `spawn_agent` 自行派生）。`/plan` 不是单独的路径：同一个主 Agent 先只用只读工具探索并写出计划，用户批准后再带全部工具执行（`PlanModeRunner`）。

## Architecture

- 两条执行路径共享 `ToolRegistry` / `MemoryManager` / `SnapshotService`，不要为某个模式创建孤立能力。
- 代码定位走实时探索：`glob_files` 找候选 → `grep_code` 精确定位 → `read_file` 按行段读。没有向量检索——`search_code` / `/index` / `rag` 包已于 2026-08-31 整体下线，索引天然滞后于代码且与实时探索职责重叠。
- system prompt 由 `PromptAssembler` 分层组装，内置 prompt 在 `src/main/resources/prompts/`，支持 `~/.paicli/prompts/` 和 `.paicli/prompts/` 覆盖。
- 内置 OpenSpec / Superpowers 工作流使用同一份变更的设计和任务；技能正文及参考文件经 `load_skill` 渐进加载。Superpowers 的实现任务由主 Agent 执行，不派给只读探索子 Agent。详见 `docs/workflow-skills.md`。

## Things That Will Bite You

- 改行为要同步 `AGENTS.md` / `README.md` / `ROADMAP.md`；路线图只在状态变化时更新。
- 改命令入口要联动 `CliCommandParser.java`、`InteractiveSession.handleCommand()`、`SlashCommandCatalog.slashCommandHints()`、测试、`README.md`、`AGENTS.md`。
- 改工具集要联动 `ToolRegistry.java`、Agent/Plan/SubAgent 提示词和文档。
- 模型可主动调用 `save_memory` 保存跨会话有用的稳定信息，无需用户明确要求；不要保存临时事实。
- `ctx` 表示下一轮仍会带入请求的上下文估算；`in/out/cache` 表示最近任务 LLM 调用统计，不要混用。

## Don't

- 不提交 `.env`、真实 API Key、`target/` 产物。
- 不把 `ROADMAP.md` 的未来计划写成已交付能力。
- 不在交互主路径新增裸 `System.out.println`；优先走 `Renderer.stream()`。

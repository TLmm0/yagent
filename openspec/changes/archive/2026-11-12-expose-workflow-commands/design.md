# Design

## Context

技能已经随 jar 打包并接入主 Agent，但 CLI 对未知 `/xxx` 会直接报错，不能靠模型理解来补齐命令入口。SlashCommandCatalog 是帮助和补全的数据源。

## Goals / Non-Goals

- 让用户在默认 CLI 的 `/` 菜单发现两套工作流，并选择具体阶段。
- 保留技能覆盖、禁用、按需加载和原有策略。
- 不新增独立执行器，不改变 legacy TUI / Runtime API / 微信命令协议，不自动切换或批准 `/plan`。

## Decisions

### One workflow table

WorkflowCommands 集中维护技能名、阶段、说明和参考路径。解析器将工作流保留为完整 payload，命令处理器先做本地帮助与技能状态检查。帮助和补全从同一张表生成；裸 `/` 展示两个主入口，冒号别名只按前缀补全。

OpenSpec 六个阶段为 explore / propose / apply / update / sync / archive；Superpowers 七个阶段为 brainstorm / plan / execute / debug / tdd / review / verify。write-plan 与 execute-plan 映射到 plan / execute。

### Same Agent and typed input

runAgentTurn 在 @ 引用展开前保留 SubmittedInput。路由仅解析它，生成的说明和展开内容组成 ExpandedInput，继续交给既有 Agent 或 PlanModeRunner。只读规划、快照、取消、HITL、URL 授信由现有链路执行。内部模型说明放在 prompts/injections/workflow-command.md，使用单次模板替换。

模型收到具体阶段后按需 load_skill，再读取参考文件。已存在用户/项目覆盖时遵循实际正文和文件清单，不强制读取内置版本。命令本身不执行 shell，不等于全局权限授权。

### Local failures and deployment

裸命令、help、未知阶段、技能缺失或禁用直接显示帮助/错误，不发起模型请求。内置技能正文变更将解压缓存版本升到 1.4.1。重新构建后重启进程才有新命令；/skill reload 不能升级旧 jar。

## Risks / Trade-offs

阶段路由是给模型的明确指导，具体工具选择仍由模型决定；测试验证解析、资源路径、同一次 run 加载和工具策略，不声称固定模型会完整完成所有真实任务。单独的 legacy TUI 不使用默认 CLI 解析器，使用说明明确其自然语言入口。

## Validation

覆盖所有公布命令与参考文件、主入口及别名补全、无模型帮助、禁用状态、模板字面内容、原始 URL 授信、同次加载和 /plan 写入拒绝。运行 quick 回归、构建 jar，核验最终包及本机启动缓存中的命令和资源。

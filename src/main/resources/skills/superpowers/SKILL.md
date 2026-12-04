---
name: superpowers
description: 使用 Superpowers 的需求澄清、实施计划、TDD、系统化调试、代码审查与完成前验证。用户提到 superpower/superpowers，或进行非平凡功能开发、复杂故障定位时加载；已有明确范围和批准时直接衔接相应阶段。
version: 1.1.0
author: yagent (adapted from obra/superpowers)
tags:
  - development
  - testing
  - debugging
---

# Superpowers for yagent

这是 Superpowers 7.0.2 核心工作流的 yagent 适配，官方原文按需读取。
先执行本页的工具映射和能力边界，再应用上游资料中的方法。
用户要求、项目规则与已作出的决定优先；不要因为换阶段而重新询问已经批准的事项。

默认 CLI（inline / plain）支持 `/superpowers <阶段> [任务]`：brainstorm / plan / execute / debug / tdd /
review / verify。裸 `/superpowers` 显示帮助；也支持 `/superpowers:brainstorm`、
`/superpowers:write-plan`、`/superpowers:execute-plan` 等别名。这些是技能路由，不是 shell 命令。

## 加载方法

先读 `load_skill(name="superpowers", file="references/using-superpowers/SKILL.md")`。
上游 `Skill("superpowers:<名称>")` 映射为
`load_skill(name="superpowers", file="references/<名称>/SKILL.md")`。
其它相对链接要按来源文件的目录解析为技能根内路径，再调用 `load_skill`；
不要用 `read_file` 读 ~/.paicli 下的缓存。

| 阶段 | `<名称>` |
|---|---|
| 理清需求、比较方案 | `brainstorming` |
| 列出具体实施与验证任务 | `writing-plans` |
| 主 Agent 顺序实施计划 | `executing-plans` |
| 先观察失败，再最小修复 | `test-driven-development` |
| 复现、收集证据、定位根因 | `systematic-debugging` |
| 提交结果前验证 | `verification-before-completion` |
| 检查变更与规格一致性 | `requesting-code-review` |
| 核实和处理审查意见 | `receiving-code-review` |
| 需要隔离工作目录 | `using-git-worktrees` |
| 整理交付与分支 | `finishing-a-development-branch` |

只加载当前阶段需要的原文和它用到的附带文件。不要为了走流程给小型文档修改创建无价值测试。
未经执行的测试、没有证据的结果、没有实际派发的审查，不能写成已经完成。

## yagent 工具与能力边界

- Bash → `execute_command`；Read/Glob/Grep → `read_file` / `glob_files` / `grep_code`；
  Write/Edit → `write_file` / `edit_file`。工具名称以本轮真实提供的定义为准。
- TodoWrite/TaskCreate/TaskUpdate → 项目内 Markdown 任务清单。
  已用 OpenSpec 时加载 `openspec` 并复用该变更的 `design.md`、`tasks.md` 和验收场景；
  否则使用项目约定位置（无约定时 `docs/superpowers/specs/`、`docs/superpowers/plans/`）。
- yagent 的 `spawn_agent` 只能只读探索，不能实现、写文件、跑测试；部分入口没有此工具。
  默认由主 Agent 使用 `executing-plans` 顺序实施。代码审查可在真实工具可用时派只读探索，
  否则主 Agent 按审查清单自查，并如实说明没有独立审查。
  不调用上游的实现型 subagent-driven-development / dispatching-parallel-agents 流程。
- 未提供独立 reviewer agent、模型选择、AskUserQuestion、EnterPlanMode 等宿主工具时，
  使用主 Agent 的检查、普通提问和已有 `/plan` 机制；不要虚构对应工具。
- `/plan` 规划阶段只能只读探索，不能写设计文件、执行 git 或测试命令；
  文件落盘和实际实施放到获批的执行阶段。
- 本包只提供文本工作流与参考材料，不安装上游插件 hooks、浏览器 visual companion、
  `sdd-workspace`、`task-start`、`task-done` 等辅助脚本。
  原文要求这些脚本的地方，直接用现有文件工具记录任务、决定、测试命令和结果，
  保持检查语义；不执行不存在的路径，不启动视觉服务器、不发送遥测。
- 原文中建 worktree、切分支、提交、推送、合并、清理的建议都服从用户授权和项目规则。
  已有合适工作区就继续使用；不把用户未提交改动当成可丢弃缓存。
  不因技能建议绕过 HITL、命令沙箱或微信命令白名单。

## 实施与验证

缺陷先复现并收集证据，再提出可验证假设；复杂修改先写具体文件、步骤与验收的计划。
功能或行为修复按 TDD 观察失败 → 最小实现 → 验证通过 → 必要重构。
运行与改动相称的回归，检查真实退出码和测试数量；失败或未执行明确报告。
本仓库单测须带 `-DskipTests=false` 或启用会运行测试的 profile；默认打包跳过测试。
最后对照用户要求或 OpenSpec 验收项逐项核实，保留未完成项。

上游来源、精确 commit、收录范围与 MIT 许可证见 `UPSTREAM.md` 和 `LICENSE`。

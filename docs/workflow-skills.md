# OpenSpec 与 Superpowers

yagent 自身内置 `openspec`、`superpowers` 两个技能，随 jar 分发。交互式 CLI、Runtime API / headless、微信入口都会加载技能索引；具体方法和参考文件按需通过 `load_skill` 读取。

## 开始使用

重新构建并启动新 jar 后，在 yagent 中检查：

```text
/skill list
/skill show openspec
/skill show superpowers
/openspec
/superpowers
```

裸 `/openspec`、`/superpowers` 显示帮助，不调用模型；输入 `/` 可看到这两个入口，输入主命令后按 Tab 可补全阶段。`/skill show` 用于查看技能正文。

默认 CLI（inline / plain）的工作流命令：

| 入口 | 阶段 |
| --- | --- |
| `/openspec <阶段> [任务或变更]` | `explore`、`propose`、`apply`、`update`、`sync`、`archive` |
| `/superpowers <阶段> [任务]` | `brainstorm`、`plan`、`execute`、`debug`、`tdd`、`review`、`verify` |

例如：

```text
/openspec propose 新增 provider
/opsx:apply add-provider
/superpowers debug 排查当前测试失败
/superpowers:write-plan 按已批准的设计拆解实施任务
```

OpenSpec 支持 `/opsx:<阶段>` 别名，Superpowers 支持 `/superpowers:<阶段>`，以及常用的
`/superpowers:write-plan`、`/superpowers:execute-plan`。这些别名在输入相应前缀时补全，裸 `/` 不重复罗列它们。
未指定任务时沿用当前对话，有歧义则询问；拼错阶段会在本地显示错误与帮助，禁用技能会提示先启用。

也可以直接发送自然语言（Runtime API / 微信 / legacy Lanterna TUI 继续用这种方式）：

```text
用 OpenSpec 为新增 provider 创建提案，先研究现有实现并列出验收场景。
按已批准的 OpenSpec 变更执行，使用 Superpowers 的 TDD 和完成前验证。
用 Superpowers 排查这个测试为什么失败，先复现和定位原因。
检查这个 OpenSpec 变更的任务和测试结果，然后归档。
```

默认启用，`/skill off openspec` 或 `/skill off superpowers` 可关闭；`/skill on <name>` 恢复。
安装新 jar 后重启生效；`/skill reload` 用于重新扫描当前版本的用户/项目技能，不会把正在运行的旧 jar 升级。

### OpenSpec CLI

OpenSpec 的技能文本已内置，但实际规格命令依赖 PATH 中的外部 `openspec`。本适配验证版本为 **1.17.0**：

```bash
# npm 安装需要 Node.js >=22.12.0
npm install -g @fission-ai/openspec@1.17.0
openspec --version

# 在需要接入的项目根目录初始化（本仓库已完成）
OPENSPEC_TELEMETRY=0 openspec init . --tools none --profile core --language Chinese --no-animation
OPENSPEC_TELEMETRY=0 openspec list --json
```

`--tools none` 仅表示不生成其它客户端的适配文件，yagent 使用自己的内置技能。
CLI 调用关闭遥测，以便本地流程不依赖网络。本机已有的 CLI 可继续使用；版本差异以 `openspec --help` 和具体子命令的 `--help` 为准。

`/opsx:*` 是 yagent 输入框中的工作流路由，不是 shell 命令。
它把阶段与对应技能指引交给同一个主 Agent，模型继续通过实际的 `openspec` CLI 命令和文件工具完成任务。
路由说明放在展开后的模型输入里，工具授权仍只来自用户亲手提交的命令；已有 `/plan` 模式、快照、取消与审批链路保持生效。
本接入不会安装 Codex / Claude Code 插件，也不会修改它们的全局配置。

## 两套流程怎么配合

OpenSpec 管目标、规格和可追踪的任务，使用 CLI 返回的路径和 schema。
默认 `spec-driven` 变更通常包含 `proposal.md`、`specs/`、`design.md`、`tasks.md`。
Superpowers 管实施方法：澄清需求、分解计划、TDD、定位根因、审查和验证。
同时使用时，复用同一 OpenSpec 变更的设计和任务；不另建重复计划。

OpenSpec 随包提供六项 core 流程：explore、propose、apply-change、update-change、sync-specs、archive-change。
Superpowers 随包提供十一项核心文本流程：using-superpowers、brainstorming、writing-plans、executing-plans、test-driven-development、systematic-debugging、verification-before-completion、requesting-code-review、receiving-code-review、using-git-worktrees、finishing-a-development-branch。

本仓库的规则在 `openspec/config.yaml`，正式规格在 `openspec/specs/`；进行中变更在
`openspec/changes/`，完成的变更在它的 `archive/` 子目录。检查现有内容后再创建变更。
收尾需要分别运行规格校验与实际测试：

```bash
OPENSPEC_TELEMETRY=0 openspec validate --all --strict --no-interactive
mvn test -Pquick
```

此机器的 Maven 不在 PATH 时，使用 `CLAUDE.md` 记录的 IntelliJ 内置 Maven 路径。
单独指定测试类须带 `-DskipTests=false`；默认打包会跳过测试。

## yagent 的适配边界

- `Skill` 映射为 `load_skill`；Bash / Read / Write / Edit 等映射成 yagent 实际提供的工具。
- 任务进度用项目 Markdown 记录；上游的 task-start / task-done / sdd-workspace 等脚本不安装、不自动执行。
- `spawn_agent` 只有只读探索能力。实现与测试由主 Agent 顺序完成；缺少独立审查时要如实说明。
- `/plan` 阶段可以加载技能并读取已有文件，不能运行 CLI 或写入规划文档；进入已批准的执行阶段后才落盘。
- 微信可加载技能和读取参考文件；执行 CLI 仍受精确命令白名单限制，加载技能不增加权限。
- 没有打包 Superpowers 的完整宿主插件、自动 hooks、视觉 companion 或实现型子 Agent 运行器。
- 不自动创建 worktree、提交、推送或合并；按用户授权和项目规则处理。

## 实现与维护

`SkillRuntime` 为三个入口创建同一套 registry / buffer 接线；每会话独立 buffer。
同名技能优先级仍是内置 < `~/.paicli/skills/` < `<workspace>/.paicli/skills/`，禁用状态保存在 `~/.paicli/skills.json`。
内置缓存仍在 `~/.paicli/skills-cache/`；缓存不可用时报告警告，继续加载用户与项目技能。

资源位于 `src/main/resources/skills/openspec/`、`src/main/resources/skills/superpowers/`。
每包 `SKILL.md` 是 yagent 适配，`references/` 是固定版本的官方文本，`UPSTREAM.md`
记录版本、来源、哈希和更新步骤，`LICENSE` 保留上游 MIT 许可。
OpenSpec explore 原文拆成连续两部分，其余原文未改写；适配正文说明宿主工具与授权规则优先。

上游：[Fission-AI/OpenSpec](https://github.com/Fission-AI/OpenSpec)、[obra/superpowers](https://github.com/obra/superpowers/tree/22f0b463e7a5e579904dd6211a520321035526f7)。
升级资源时同步更新 `SkillBuiltinExtractor` 的文件清单和 `CURRENT_VERSION`，不要扩大读取预算。

验证命令：

```bash
mvn test -Dtest=WorkflowSkillsTest,SkillBuiltinExtractorTest,SkillRegistryTest,LoadSkillToolTest,SkillFilesTest,SkillMidRunInjectionTest,MainHeadlessAgentTest,WechatPolicyDeciderTest -DskipTests=false
mvn test -Pquick
```

这些测试验证资源完整提取、渐进加载、预算、覆盖/禁用、工作区隔离、headless 同一次 run 注入及微信权限边界，不调用真实 LLM。

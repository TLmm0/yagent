# 提示词目录

yagent 的模型指令模板统一在这里维护。原来散落在 Java 中的摘要、收尾检查、计划衔接、Harness、评测裁判和上下文注入指令也已移入本目录。Java 负责选择模板、填入运行数据和执行策略检查。

## 按用途查找

| 想调整的内容 | 文件 |
| --- | --- |
| 身份、语言、工具与浏览器规则 | [base.md](base.md) |
| 表达语气 | [personalities/calm.md](personalities/calm.md) |
| 主 Agent 的工作方式和回复格式 | [modes/agent.md](modes/agent.md) |
| 只读探索子 Agent | [modes/subagent-explorer.md](modes/subagent-explorer.md) |
| `/plan` 如何探索、提问和输出计划 | [modes/plan.md](modes/plan.md) |
| 计划补充、回答澄清问题、批准后执行、越界提醒 | [plan/](plan/) |
| 三种审批模式的模型说明 | [approvals/](approvals/) |
| 上下文管理与无工具模型的行为 | [context/](context/) |
| 最终交付要求 | [handoff.md](handoff.md) |
| 摘要必须保留什么（四条摘要路径共用） | [memory/retention-rules.md](memory/retention-rules.md) |
| 摘要助手的 system prompt | [memory/summary-system.md](memory/summary-system.md) |
| 单次摘要 / 分段摘要 / 合并摘要 / 整段摘要 | [summary.md](memory/summary.md)、[map.md](memory/map.md)、[reduce.md](memory/reduce.md)、[full.md](memory/full.md) |
| 停滞提醒、预算用尽后收尾、取消后的历史标记 | [agent/](agent/) |
| 空回复、正文伪造工具调用、未验证声称、交付自检 | [agent/completion/](agent/completion/) |
| 图片、LSP 诊断、已加载 Skill、记忆索引、记忆变化通知的注入说明 | [injections/](injections/) |
| 用户配置的 hook 输出交给模型时套的说明（SessionStart / UserPromptSubmit / 工具前后 / Stop 要求继续） | [hooks/](hooks/) |
| `/better-harness` 专家审查、三路问题与 Lead 汇总 | [harness/](harness/) |
| 评分裁判、两两比较裁判 | [eval/rubric-judge.md](eval/rubric-judge.md)、[eval/pairwise-judge.md](eval/pairwise-judge.md) |
| 摘要事实核对、代码搜索评测的模型指令 | [eval/summary-fact-checker.md](eval/summary-fact-checker.md)、[eval/code-search.md](eval/code-search.md)（仅评测使用） |

## 修改后如何生效

**修改内置版本**：直接编辑这里的 Markdown，然后运行 `mvn package`，重启新构建的 jar。Maven 会自动把整个目录打入 jar，无需额外登记文件清单。

**只调整某个用户或项目的分层提示词**：以下文件支持既有的整文件覆盖：

- `base.md`、`handoff.md`
- `personalities/calm.md`
- `modes/agent.md`、`modes/subagent-explorer.md`、`modes/plan.md`
- `approvals/*.md`、`context/*.md`

把文件按相同相对路径放到 `~/.paicli/prompts/`（用户级）或 `<项目>/.paicli/prompts/`（项目级）。例如 `.paicli/prompts/modes/agent.md`。优先级是 **项目级 > 用户级 > jar 内置**；重启会话即可使用，无需重新打包。覆盖 `base.md` 时必须保留 `## Language`。

`agent/`、`plan/`、`memory/`、`injections/`、`hooks/`、`harness/`、`eval/` 是原来写在 Java 中的内部指令，保留原来的内置加载行为，**不读取用户/项目覆盖**。修改这些文件需要重新打包；此次整理没有扩大覆盖权限或改变审批策略。

## 模板变量

内部模板使用 `{{变量名}}`。变量由对应调用方提供，名称不能随意更改：

| 模板 | 变量 |
| --- | --- |
| `memory/summary.md` | `retentionRules`、`conversation` |
| `memory/map.md` | `retentionRules`、`part`、`total`、`conversation` |
| `memory/reduce.md` | `retentionRules`、`total`、`summaries` |
| `memory/full.md` | `retentionRules` |
| `plan/request.md` / `revise.md` / `answer.md` | `planningInstruction` + `goal` / `feedback` / `answer` |
| `plan/out-of-scope.md` | `tools` |
| `agent/budget-finalization.md` / `stagnation-nudge.md` | `reason` / `rounds` |
| `agent/completion/textual-tool-call.md` | `tool` |
| `agent/completion/unverified-claim.md` | `phrases`、`missing`、`invoked` |
| `injections/loaded-skills.md` / `memory-index.md` / `memory-update.md` | `skills` / `expandMarker` / `expandMarker` |
| `injections/tool-image.md` | `tool` |
| `injections/workflow-command.md` | `skill`、`action`、`description`、`references`、`request` |
| `hooks/session-context.md` / `prompt-context.md` | `content` |
| `hooks/tool-note.md` | `event`、`content` |
| `hooks/stop-continue.md` | `reason` |
| `harness/specialist-system.md` / `lead-system.md` | `skillGuidance` |
| `harness/specialist-user.md` | `depth`、`lane`、`question`、`evidence` |

替换只进行一遍，插入内容中的 `{{...}}`、百分号、美元符号和反斜杠都会原样保留；缺变量或缺资源会报告文件路径。`memory/retention-rules.md` 只维护一份，四条摘要路径都会使用它。

内部模板保留文件原有空白，尤其不要随意去掉 `agent/completion/origin.md` 的末尾换行或注入前缀的空行。来源说明（如“程序自动发出，不是用户说的话”）也是提示词的一部分。

## 其他模型上下文的入口

下列内容有独立的格式或加载约定，在这里统一提供导航：

- [项目记忆 PAI.md](../../../../PAI.md)：每个项目根目录加载；`/init` 根据项目事实生成。模型可主动调用 `save_memory` 保存跨会话有用的稳定信息，无需用户明确要求；`/save` 可手动保存，`/memory` 用于管理。
- [内置 Skills](../skills/)：每个技能仍以 `SKILL.md` 和附带文件组成独立包，用户/项目技能分别在 `~/.paicli/skills/`、`.paicli/skills/`。
- [工具定义 ToolRegistry.java](../../java/com/paicli/tool/ToolRegistry.java)：工具描述与 JSON Schema 参数协议保持在一起；MCP 工具说明及 server instructions 由外部服务提供。
- [PromptAssembler.java](../../java/com/paicli/prompt/PromptAssembler.java)：决定 system prompt 组装顺序；日期、工作目录、Git 快照、记忆条目等动态数据仍由代码生成。
- [评测数据集](../../../test/resources/eval/)：题目、Rubric、参考答案和测试夹具是评测数据，保留在测试资源中。

本 README 不会注入模型。检查实际组装出的 system prompt，可在交互会话使用 `/export`。

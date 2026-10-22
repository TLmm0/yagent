# 第 19 期：Prompt 分层架构

> 当前状态：已落地，2026-10-20 补齐内部指令的集中管理。最新文件清单与编辑方法见 [提示词目录说明](../src/main/resources/prompts/README.md)。

## 目标

第 19 期解决的是 prompt 可维护性问题：

1. 调 prompt 不再需要改 Java 源码。
2. 不同职责的 prompt 分层存放，避免一个超长字符串承担所有职责。
3. 稳定内容在前，动态上下文在后，尽量提高 prompt cache 命中。
4. Agent / SubAgent 共用组装器，`/plan` 的规划说明随用户消息注入。
5. 用户可以覆盖内置 prompt，项目也可以覆盖 prompt。

## 已落地范围

主模块：

```text
src/main/java/com/paicli/prompt/
├── PromptAssembler.java
├── PromptContext.java
├── PromptMode.java
└── PromptRepository.java
```

内置 prompt 资源：

```text
src/main/resources/prompts/
├── base.md
├── handoff.md
├── approvals/
│   ├── auto.md
│   ├── never.md
│   └── suggest.md
├── context/
│   ├── context-management.md
│   └── no-tools.md
├── modes/
│   ├── agent.md
│   ├── plan.md
│   └── subagent-explorer.md
├── agent/                 # 预算、停滞、取消、收尾检查
├── plan/                  # 请求、补充、澄清回答、批准执行、越界说明
├── memory/                # 摘要四条路径与共用保留要求
├── injections/            # 图片、LSP、Skill、记忆索引注入说明
├── harness/               # Better Harness
├── eval/                  # 评分、两两比较、事实核对、代码搜索
└── personalities/
    └── calm.md
```

接入点：

- `Agent`：默认 ReAct system prompt 由 `PromptAssembler` 组装。
- `SubAgent`：只读探索者的 system prompt 由 `PromptAssembler` 组装。
- `PlanModeRunner`：同一个主 Agent 先只读规划、批准后执行；`modes/plan.md` 随用户消息注入。
- `ConversationHistoryCompactor`、`CompletionGate`、`AgentBudget`、`BetterHarnessRunner`、评测裁判等：经 `PromptRepository` 读取相应内部指令。

旧 `PlanExecuteAgent` / `Planner` / Team 模式及对应资源已下线。

## 组装顺序

`PromptAssembler` 固定按下面顺序组装：

```text
base
personality
mode
approval
runtime_context
project_context
skills
context_mgmt
handoff
```

其中 `runtime_context`、`project_context` 和 `skills` 是运行期动态段：

- 当前日期 / 系统时区
- `memoryContext`
- `externalContext`（例如 MCP resource index）
- `skillIndex`

## 覆盖规则

分层 system prompt（base、personality、mode、approval、context、handoff）及 `/plan` 的 `modes/plan.md` 按下面优先级读取：

1. jar 内置：`src/main/resources/prompts/...`
2. 用户级覆盖：`~/.paicli/prompts/...`
3. 项目级覆盖：`.paicli/prompts/...`

例如：

```text
~/.paicli/prompts/base.md
~/.paicli/prompts/modes/agent.md
.paicli/prompts/modes/subagent-explorer.md
```

覆盖是“整文件替换”，不是局部 merge。

`agent/`、`plan/`、`memory/`、`injections/`、`harness/`、`eval/` 是从 Java 抽出的内部指令，走 `loadBuiltinRequired()` / `renderBuiltinRequired()`，保持只读内置资源的原有行为。编辑这些 Markdown 后需重新打包并重启。`{{name}}` 模板变量只替换一次，插入的对话、规则、证据不再解析；缺失资源或变量会明确报错。

## 校验规则

`base.md` 或最终组装结果必须包含：

```markdown
## Language
```

这个 section 用来保证模型默认跟随中文输出。用户覆盖 `base.md` 时如果删掉该 section，启动或调用 prompt 组装会失败。

## 第十九期初次落地记录

- [x] 新增 `PromptMode` / `PromptContext` / `PromptRepository` / `PromptAssembler`
- [x] 新增内置 Markdown prompt 资源
- [x] 支持用户级覆盖 `~/.paicli/prompts/...`
- [x] 支持项目级覆盖 `.paicli/prompts/...`
- [x] 校验 `## Language`
- [x] ReAct 接入
- [x] Plan task executor 接入
- [x] Multi-Agent 三角色接入
- [x] Planner 接入
- [x] 写 `PromptAssemblerTest`
- [x] 更新 `AGENTS.md`
- [x] 更新 `README.md`
- [x] 更新 `ROADMAP.md`
- [x] 写 prompt 审计模板

## 第十九期历史测试记录

已执行：

```bash
mvn test -Dtest=PromptAssemblerTest,PlannerTest,PlanExecuteAgentTest,SubAgentTest,AgentOrchestratorTest,AgentMemoryHintTest
```

结果：通过，28 个测试，0 failures / 0 errors。

## 当前边界

- 摘要的单次、分段、合并、整段发送共用 `memory/retention-rules.md`，Java 只注入变量；长期记忆不做自动事实抽取。
- 覆盖策略是整文件替换，不做 YAML frontmatter、递归 include 或局部 patch。
- `/export` 可导出当前 ReAct 会话及完整 system prompt。内部指令按触发时机进入会话，不会在启动时全部注入。
- 项目 `PAI.md`、Skill 包、工具定义和外部 MCP instructions 保持原有加载约定，目录 README 提供导航。

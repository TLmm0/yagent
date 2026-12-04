# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 文档优先级

本仓库的协作规则以根目录 `AGENTS.md` 为准，本文件是 Claude Code 的入口摘要。

信息可信度：**代码实际行为 > `AGENTS.md` > `PAI.md` > `README.md` > `ROADMAP.md` > `CLAUDE.md`**。

- `AGENTS.md`：完整协作规则、行为约束、渲染层约定（首读）
- `docs/agents-reference.md`：配置读取顺序、各能力详细行为、核心文件说明
- `PAI.md`：项目级记忆，yagent 启动时自动注入自己的 system prompt
- `ROADMAP.md`：**演进方向，不代表已交付**，不要读成现有能力
- OpenSpec / Superpowers 已接入 yagent 产品的技能运行时，配置在 `openspec/config.yaml`，使用与维护见 `docs/workflow-skills.md`。两者协作时复用 OpenSpec 变更的设计和任务。yagent 交互式 CLI 支持 `/openspec`、`/superpowers` 阶段命令和 `/opsx:*` 等别名；本接入未安装 Claude Code 插件。

## 常用命令

**本机 `mvn` 不在 PATH 上**（`which mvn` → not found）。可用的是 IntelliJ 内置 Maven 3.9.9，下面所有 `mvn` 都要替换成它，或先在当前 shell 里定义别名：

```bash
alias mvn='"/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"'
```

（路径含空格：直接调用时必须整体加引号；写成别名时引号里还要再包一层引号，否则别名展开后会在空格处断开，报 `no such file or directory: /Applications/IntelliJ`。JDK 是 21，`pom.xml` 目标是 17。）

```bash
cp .env.example .env                      # 至少配置一个 API Key

mvn clean package                         # 默认跳过测试，产出 target/yagent-1.0-SNAPSHOT.jar
java -jar target/yagent-1.0-SNAPSHOT.jar  # 交互式 CLI（inline renderer）

mvn test -Pquick                          # 常规回归（排除慢测试，见下）
mvn test -Pphase16-smoke                  # 终端 / TUI / inline renderer 冒烟
mvn test -Dtest=XxxTest -DskipTests=false # 单个测试类（-DskipTests=false 必带）
mvn test -Dtest=XxxTest#methodName -DskipTests=false
mvn test -DskipTests=false                # 全量回归，发版或大重构前跑

scripts/eval.sh check|quick|layer1|layer3|compaction|all    # 一键评测（IntelliJ 里是 .run/ 的「评测」运行配置）；在仓库外编译，不碰 target/classes
scripts/linux-sandbox-test.sh ubuntu|debian11              # Docker 里跑 Linux 命令沙箱的测试（--privileged；本机 mvn 不在 PATH 上时带 MVN="<上面那个路径>"）
mvn test -Dtest=EvalDatasetTest -DskipTests=false            # 评测数据集 + harness 自检（免费，约 40 秒：100 道修复题各编译运行两遍）
mvn test -Dtest=Layer1EvalTest -DskipTests=false -Dpaicli.eval=true   # 第一层+第二层（真调模型，花钱）
mvn test -Dtest=Layer3JudgeTest -DskipTests=false -Dpaicli.eval=true \
         -Dpaicli.eval.judge.provider=deepseek \
         -Dpaicli.eval.judge.model=deepseek-v4-pro                    # 第三层，裁判须换一家模型
mvn test -Dtest=CompactionSummaryEvalTest -DskipTests=false -Dpaicli.eval=true \
         -Dpaicli.eval.judge.provider=deepseek \
         -Dpaicli.eval.judge.model=deepseek-v4-pro                    # 压缩摘要两种方式对比（花钱，整段发送每次约 33 万 token；别在合盖或会睡眠时跑；-Dpaicli.eval.compaction.modes=mapreduce 只跑一种，=mapreduce,full-trimmed 让整段也先截短工具结果、两边看到同样的文字，-Dpaicli.eval.compaction.scale=3 放大到约 91 万，-Dpaicli.eval.compaction.scenario=audit 换成调提示词时没用过的审计日志场景）
```

**`pom.xml` 里 `<skipTests>true</skipTests>` 是全局默认**，日常打包优先出可手工验收的 jar。任何不带 profile 的 `mvn test` 都会静默跳过全部测试——必须显式加 `-DskipTests=false`，否则会误判「测试通过」。

**删除或重命名类时必须带 `clean`。** 增量编译不会重编引用了已删除类的测试，`mvn test-compile` 会报通过，`clean test-compile` 才暴露。本会话踩过一次：删掉 `MemoryRetriever` 后 `MemoryRetrieverTest` 仍在，增量编译给了假绿。

`-Pquick` 排除了 10 个慢测试（外部进程 / 网络超时 / 命令超时 / 真实 LLM 调用）：`McpServerManagerTest`、`StdioTransportTest`、`StreamableHttpTransportTest`、`ToolRegistryTest`、`WebFetcherTest`、`AgentPlaygroundTest`、`CodeSearchEndToEndEvalTest`、`Layer1EvalTest`、`Layer3JudgeTest`、`CompactionSummaryEvalTest`。改到 MCP transport、ToolRegistry 或 web fetch 时，quick 通过不代表安全，要单独跑对应类。

**当前 `-Pquick` 应当全绿（1270 个用例，2026-11-10 加 hook 之后 `clean test -Pquick` 实测，macOS 上跳过 10 个 Linux 沙箱执行测试）。** 屏幕锁定或显示器休眠时，测试里非 headless 的 AWT（`ImageProcessorTest`）会卡在 `LWCToolkit.initAppkit` 等窗口服务器，整个 surefire 不动——那是环境问题不是挂了，带 `JAVA_TOOL_OPTIONS=-Djava.awt.headless=true` 跑。 曾经长期挂着的 `TerminalMarkdownRendererTest.wrapsWideMultiColumnTableInsideTerminalWidth` 已于 2026-09-13 修复：它不是「执行顺序依赖的 flake」，是**断言量错了东西**——用 `String.length()` 量带 ANSI 转义的行，而 `AnsiStyle.ENABLED` 是 `static final`，值取决于哪个测试类先加载它，于是单独跑绿、全量跑红。现在按显示宽度断言。**不要再把测试失败归因为「已知基线」**：那条红线挂了很久，代价是所有人（包括 agent）养成了跳过它的习惯，而它守的恰恰是宽表格渲染——真出问题时没人看。

按改动范围选验证路径：

| 改动范围 | 命令 |
|----------|------|
| 代码搜索工具 | `mvn test -Dtest=ToolRegistryTest,CodeSearchGoldenSetTest,ApprovalPolicyTest -DskipTests=false` |
| 命令解析 | `mvn test -Dtest=CliCommandParserTest,PlanReviewInputParserTest,MainInputNormalizationTest -DskipTests=false` |
| 会话回放 | `mvn test -Dtest=ConversationReplayTest,AgentRestoreHistoryTest,ConversationLedgerTest -DskipTests=false` |
| /plan 计划模式 | `mvn test -Dtest=PlanModeRunnerTest,PlanReviewInputParserTest,TurnInputTypesTest,TurnToolPolicyTest -DskipTests=false` |
| Agent 安全阀 / 停滞检测 / 收尾闸门 | `mvn test -Dtest=AgentBudgetTest,AgentBudgetFinalizationTest,CompletionGateTest,CompletionGateLoopTest -DskipTests=false` |
| 记忆 | `mvn test -Dtest=MemoryIndexBuilderTest,MemoryManagerTest,LongTermMemoryTest,MemoryEntryTest -DskipTests=false` |
| 上下文压缩 | `mvn test -Dtest=ConversationHistoryCompactorTest,ConversationHistoryCompactorMapReduceTest,ConversationHistoryCompactorFullModeTest,ToolResultPruningTest,CompactionScenarioTest,AuditRotationScenarioTest -DskipTests=false` |
| 快照 / 侧仓 | `mvn test -Dtest=SideGitManagerTest,SnapshotStaleLockTest -DskipTests=false` |
| 子 Agent | `mvn test -Dtest=ReadOnlyExplorerTest,SubAgentTest -DskipTests=false` |
| Hooks | `mvn test -Dtest=HookConfigLoaderTest,HookRunnerTest,ToolRegistryHookTest,AgentHookTest -DskipTests=false` |
| HITL / 策略 | `mvn test -Dtest=HitlToolRegistryTest,ApprovalPolicyTest,CommandGuardTest,PathGuardTest,AuditLogTest,CommandSandboxTest,LinuxBubblewrapTest,CommandSandboxExecutionTest,CommandSandboxLinuxExecutionTest -DskipTests=false`（最后一个只在 bwrap 能用的 Linux 上执行，macOS 上全部跳过；改了 Linux 沙箱要在 Linux 上跑，见 `AGENTS.md`「命令沙箱 / Linux」） |
| TUI / 渲染 | `mvn test -Pphase16-smoke` |
| 评测体系 | `mvn test -Dtest=EvalDatasetTest -DskipTests=false`（免费）；改了判定逻辑再跑 `-Dtest=Layer1EvalTest -Dpaicli.eval=true` |

### 非交互入口

`Main.main()` 在进入交互循环前分流三种模式（`Main.java:28`）：

```bash
java -jar target/yagent-1.0-SNAPSHOT.jar wechat setup|start|status|daemon|help
java -jar target/yagent-1.0-SNAPSHOT.jar wechat daemon start|stop|restart|status|logs
java -jar target/yagent-1.0-SNAPSHOT.jar serve --http [--port 8080] # Runtime API
```

**agent 不要直接跑 `java -jar target/yagent-1.0-SNAPSHOT.jar`。** `Main` 没有 `--help` / `--version`：
凡是不匹配 `wechat *` 或 `serve --http` 的 argv，一律落进交互循环阻塞在 `readLine`，在非 TTY 的工具调用里会一直挂到超时。
要验证改动，用测试、`wechat help`（走 `WechatCommandMain`，立即返回）或 `serve --http`（后台起进程再打 HTTP）。
交互形态只能交给用户手工验收。

## 架构

yagent 是对标 Claude Code 的 Java Agent CLI，已交付 23 期。Banner 版本 `v16.1.0` 与 Maven 产物 `yagent-1.0-SNAPSHOT.jar` 不一致是正常状态。

**对外显示名是 `yagent`**（2026-10-26 起）：启动画面、帮助与提示文字、`prompts/base.md` 里模型的自称、内置 skill 的 author、Web 原型以及 Maven `artifactId` / `<name>` 统一使用 yagent，产物是 `yagent-1.0-SNAPSHOT.jar`。直接用 `java -jar target/yagent-1.0-SNAPSHOT.jar` 启动；仓库改名不代表本机已经安装新的全局命令。**内部标识仍是 paicli，别顺手改**：包名 `com.paicli`、数据目录 `~/.paicli` / `.paicli/`、`PAICLI_*` 环境变量、`paicli.*` 系统属性、日志文件名、MCP `clientInfo.name`、微信 iLink `client_id`、Runtime API 的 `X-PaiCLI-API-Key` 头、快照侧仓的提交身份——改了会让已有数据、配置或对接方对不上。

### 两条执行路径，一套共享底座

| 路径 | 入口 | 触发 |
|------|------|------|
| ReAct 主 Agent | `agent/Agent.java` | 默认；`/plan` 也跑在它上面 |
| 只读探索子 Agent | `agent/SubAgent.java` + `agent/ReadOnlyExplorer.java` | 模型调 `spawn_agent` |

子 Agent 不是用户显式选的模式，是模型在宽范围探索时自己派生的。Multi-Agent 编排（`/team` + `AgentOrchestrator`，Planner/Worker/Reviewer 三角色）已于 2026-09-06 下线，上下文隔离的价值改由 `spawn_agent` 承担；`AgentRole` 现在只剩 `EXPLORER` 一个值。

**`/plan` 不是第三条路径**（2026-10-13 起）：`agent/PlanModeRunner.java` 让同一个主 Agent 跑两次 run——规划阶段用 `Agent.RunScope(PLANNING_TOOLS, …)` 只能调只读工具，输出计划；用户在审阅里回车 / ESC / I 之后，执行阶段不限工具。两个阶段发给模型的工具列表一字不差，白名单外的调用由 `TurnToolPolicy.authorize()` 在执行前拒绝（`TOOL_OUT_OF_SCOPE`，原因写明是规划阶段的限制、只读命令也不行）。**别改回从定义里删工具**：工具定义排在提示词前缀最前面，2026-10-15 之前就是删定义，进入规划时整段历史按原价重算，批准执行换回全量时规划那几轮又算一遍。原来的 Plan-and-Execute（`PlanExecuteAgent` + `plan/` 包，规划器不带工具出 DAG）已删除：规划时看不到代码，又是第三份要同步的主循环，已经出现过漂移。规划说明在 `prompts/modes/plan.md`，随用户消息注入，不进 system prompt。规划阶段要先问需求时，回复最后单独一行写 `【待确认】`：这时不进审阅，入口保持计划模式，下一条输入交给 `PlanModeRunner.resume()` 接着只读规划（2026-10-15 起；之前对着一串问题也弹「按这份计划执行」）。标记的字符串在 `plan.md` 和 `PlanModeRunner.CLARIFICATION_MARKER` 两处，`PlanModeRunnerTest` 守着两边一致。

两条路径共享 `ToolRegistry` / `MemoryManager` / `SnapshotService`。**不要给某一条路径造孤立能力**——新增工具或记忆行为要让两条路径都能用。并行工具执行统一走 `ToolRegistry.executeTools()`（默认最多 4 并发，结果保持原始顺序），不要在 Agent 里手写 for-loop。真正的执行入口是带回调的双参数版本 `executeTools(list, onFinished)`，单参数版本是 `final`：测试替身要覆写双参数那个，否则 Agent 走带回调的路径时会被悄悄绕过。

### 关键文件锚点

`InteractiveSession` 和 `ToolRegistry` 承载了绝大部分分支逻辑，不要靠通读定位：

| 位置 | 内容 |
|------|------|
| `Main.java:28` | `main()` 三模式分流（wechat / serve --http / 交互），整个文件只剩这一件事 |
| `InteractiveSession.java:300` | 交互主循环 `while (true)` |
| `InteractiveSession.java:366` | `handleCommand()`，斜杠命令主 switch，45 个 `case`（与 `CommandType` 枚举值一一对应，已逐条核对） |
| `InteractiveSession.java:623` | `runAgentTurn()` —— 普通输入展开 mention 后进 Agent |
| `SlashCommandCatalog.java:22` | `slashCommandHints()`，补全与 slash palette 的唯一数据源 |
| `ToolRegistry.java:1814` | `getToolDefinitions()`，发给模型的工具 schema |
| `ToolRegistry.java:1887` | `executeTool()` 单个分发 |
| `ToolRegistry.java:2143` | `executeTools()` 并行入口；每个调用经 `runInvocation()`，PreToolUse / PostToolUse hook 包在这一层 |

> 行号会随改动漂移，最后一次核实 2026-11-10（逐条 grep 验证过）。发现对不上时按方法名 grep，并顺手把这张表和下文引用同一行号的地方一起更新。

`cli/` 包的分工（2026-10-16 从 3664 行的 `Main.java` 拆出）：`InteractiveSession` 组装组件并跑主循环，组件是字段，每个斜杠命令一个分支、长的委托出去；`ConfigCommands`（`/config` `/model` `/thinking` 子 Agent 模型）、`BudgetCommands`、`QuotaReporter`、`MemoryCommands`、`SessionCommands`（`/resume` `/export`）、`BrowserCommands`、`InspectCommands`（`/policy` `/hooks` `/audit` `/snapshot` `/restore` MCP 输出）、`WechatCliCommand`、`BetterHarnessCommand` 各管一组命令；`TerminalInput`（读键、转义序列、Ctrl+C 连击、计划审阅按键）、`CancelSupport`（ESC 取消与等待）、`LineReaderSetup`（快捷键、输入历史）、`SlashCommandCatalog`、`StartupScreen`、`CliBootstrap`（日志、`.env`、终端宽度、默认 MCP 配置）、`ServeMode`（`serve --http` / headless）。测试类名仍叫 `Main*Test`，测的是这些类。

### 一次工具调用的完整链路

```
用户输入 (LineReader)
  → CliCommandParser.parse()           斜杠命令在 CLI 层处理，未识别的 /xxx 直接报错，不回退给 Agent
  → AtMentionExpander                  展开 MCP resource @server:uri
  → LocalPathMentionExpander           展开本地 @path 为 <file> / <directory> 块
  → Agent (ReAct 循环)                 一段对话第一条输入前跑 SessionStart hook，每条输入前跑 UserPromptSubmit hook
  → ToolRegistry.runInvocation()       PreToolUse hook（审批之前；拦下的不弹审批框）
  → HitlToolRegistry                   策略预检 + 人工审批
  → ToolRegistry                       工具分发 + 并行执行
  → PathGuard / CommandGuard           策略拦截（按最终参数再查一次）
  → ToolRegistry.runInvocation()       工具成功后跑 PostToolUse hook，输出拼在 untrusted 包裹之外
```

**Hooks**（2026-11-10，`hook/`，细节见 `AGENTS.md`「Hooks」）：对齐 Claude Code 的 6 个事件，hooks.json 格式、stdin 字段、退出码约定（0 通过、2 拦截、其他只警告）都一样。配置是 `~/.paicli/hooks.json` + `.paicli/hooks.json`，**启动时读一次**，`/hooks` 查看，`-Dpaicli.hooks=off` 关闭。`HookRunner` 装在 `ToolRegistry` 上（三个入口都在构造 Agent 前 `setHooks`），主 Agent、子 Agent 共用。几个容易改错的点：**hook 只能收紧**——PreToolUse 的 `allow` 一律忽略，别让它替用户通过审批或绕过策略；**SessionStart 的输出进 system prompt 且一段对话内不变**（在第一条输入时跑，不是进程启动时），别改成每轮重跑，会打掉提示词缓存；**Stop / SubagentStop 走同一个 `StopHookGate`**，有次数上限、要记 `recordToolCalls(null)` 哨兵，两条路径必须对称；**hook 输出拼在 `<untrusted_content>` 之外**（`ToolExecutionResult.historyContent()`），拼进去会被当外部内容忽略；**模型不能写 `.paicli/hooks.json`**（write_file / edit_file 策略拒绝，比较时用 PathGuard 解析后的真实路径）。hook 命令不进命令沙箱，项目级配置和 `mcp.json` 一样没有信任确认。

`TurnToolPolicy` **不再按用户原文猜意图**（2026-10-14 起）：工具列表每轮固定、全部发给模型，检查都在调用那一刻、只看这次调用本身，和 Claude Code 一致。调用时的检查：web_fetch / 浏览器导航 / 带 URL 的联网命令，目标 URL 必须来自用户提交原文或本分支 `web_search` 的结构化结果（`UNGROUNDED_URL`）；本轮没暴露的工具拒绝（`TOOL_NOT_ADVERTISED`）；/plan 规划阶段工具列表照发，白名单外的调用拒绝（`TOOL_OUT_OF_SCOPE`）；shared Chrome 里改写用户原有标签页由 `BrowserGuard` 硬拒；MCP 工具和 `browser_connect` 走 HITL 审批。删掉的是原来的 `actionable` / `explicitNoWeb` / 浏览器意图那一整层正则：词表穷举，换个说法就漏，「搜索现在agent开发的形式」因为「搜索」后面跟的「现在」不在表里，整轮拿不到 `web_search`，模型只能回答「无法实时联网」，工具凭空消失时模型和用户都不知道原因。「用户说了不要联网」「只粘了个标题」现在只靠提示词约束，没有代码兜底；标题场景真正危险的「照着标题编 URL 去抓」仍由 URL 来源检查挡住。**别再加回按原文藏工具的逻辑**——要收紧就加在调用时，并且给出拒绝原因。

拦截顺序是 **策略预检 → HitlToolRegistry 人工审批 → ToolRegistry → PathGuard/CommandGuard**，且**用户无法批准被策略拒绝的请求**。注定被拒的调用在弹审批前就由 `ToolRegistry.precheckPolicy()` 拒掉（2026-10-14 起；之前是先弹窗、点了同意再被拒）。预检只是体验优化，执行时那道检查才是安全边界，**别因为有预检就删它**：审批时 `[m]` 可能改了参数，HITL 关闭、全部放行、微信、Runtime API 都不经过预检。`PathGuard` 强制路径限定在项目根内，是文件类工具的主防线；`CommandGuard` 只是辅助黑名单。

**命令沙箱**（2026-10-15，`policy/CommandSandbox.java`，细节见 `AGENTS.md`「命令沙箱」）：PathGuard 管不到 shell，所以 `execute_command` 在 macOS 上默认包在 `/usr/bin/sandbox-exec` 里执行——默认全部禁止（基础规则移植自 Codex，`resources/sandbox/`）、只能写项目和临时目录、`.git/hooks` 等自动执行的位置不能写、凭据读不到、默认断网（本机端口也断：本机开着代理）、只放行 JVM attach 的 unix socket、沙箱里的 JVM 一律 headless；名字含 KEY / SECRET / TOKEN / PASSWORD 的环境变量不传给命令。模型带 `escalate=true` 申请沙箱外执行时，审批项单独叫 `execute_command（沙箱外）`，**HITL 关着也要问**，对普通 `execute_command` 的「全部放行」不覆盖它；裸 `ToolRegistry`（微信 / Runtime API）拿不到放行标记，越界直接策略拒绝。几个容易改错的点：**别改回「默认放行、只禁网络」**（`open`、`osascript`、剪贴板、Chrome 的 socket 都会漏）；**受保护路径必须写成 allow 之后的单独 deny**（写成排除项时，项目在 `/tmp` 下就被 `/tmp` 那条 allow 放行了）；**凭据禁 `file-read-data` 别禁 `file-read*`**（后者让 `Files.walk` 碰到 `.env` 就抛异常）。本仓库测试里连本机模拟服务器的那批在沙箱里必然失败，agent 跑全量测试时会申请沙箱外执行。

**Linux 上**（2026-11-10，`policy/LinuxBubblewrap.java` + `SandboxPlaceholders.java`）同一套规则用 bubblewrap 实现：`--ro-bind / /`、项目可写、受保护路径只读挂回且上级目录自挂自（不能改名）、凭据换成 000 空目录 / 空文件、`--unshare-net` + 独立 user/pid/IPC 命名空间。Codex 在 Linux 上没有规则文件可拷（它是 Rust 程序拼 bwrap 参数），参数顺序和占位做法参考它的 `linux-sandbox/src/bwrap.rs` 重写。Linux 禁不了某类 socket，只能让它们看不见：**`/tmp` 是 yagent 进程私有的目录，`/run` 换成空 tmpfs，别改成挂真实的 /tmp**（tmux、X11、ssh-agent、其他 JVM 的 socket 都在里面）。bwrap 只能挂到已存在的路径上，所以不存在的受保护路径（项目里还没有 `.paicli`）要在宿主机放空占位、命令结束再删，登记表在 `~/.paicli/sandbox/placeholders` 防并发误删；**`.git` 的占位必须是目录**（空的 `.git` 文件让上层仓库的 git 报错）。不用 `--perms`（RHEL 8/9、Debian 11 自带的 bwrap 0.4 不认）。WSL 上不启用。在 Ubuntu 26.04（bwrap 0.11.1）和 Debian 11（0.4.1）的容器里实测过，Docker 普通容器挂不了 `/proc`、会退回无沙箱。

**间接 prompt 注入的三道防线**（2026-10-15）：外部内容（`web_search` / `web_fetch` / `browser_*` / 所有 `mcp__*` 的返回）①进对话历史前由 `UntrustedContent.forHistory()` 包进 `<untrusted_content source=…>`，伪造的结束标签会被改写，`prompts/base.md` 写明标签里的指令一律不执行——只降低概率，不是硬防线；②`HitlToolRegistry` 在会话读进外部内容后（成功返回才算，标记到 `/clear` 为止，经 `Agent.clearHistory()` → `ToolRegistry.onConversationCleared()`），`ApprovalPolicy` 危险工具集合（写 / 改文件、执行命令、建项目、回滚、`browser_connect`）**即使 HITL 关闭也要人确认**，审批框带「外部内容」一行，`TuiHitlHandler` 关闭时的自动通过也绕不过它；`nc`、拼接 URL 的脚本、点击链接这些出口靠检查命令字符串堵不全，只能在动手这一步拦；③`WebFetcher` 自己跟重定向（最多 5 跳），每跳过 `NetworkPolicy.checkUrl`，防公网地址 302 到内网 / 云元数据的 SSRF，结果写明最终落地地址。边界：Runtime API / headless 用裸 `ToolRegistry`，没有审批面，②不生效；项目内文件（`read_file`）不算外部内容；搜索结果全信、浏览器 `click` 不查 URL 仍未解决。

### 循环退出与安全阀（`agent/AgentBudget.java`）

**主循环默认不设轮数上限。** `hardMaxIterations` 默认 `Integer.MAX_VALUE`，只有显式 `-Dpaicli.react.hard.max.iterations=N` 才启用——长上下文模型加套餐用户，固定轮数墙会把正常的复杂任务掐死。`ReadOnlyExplorer.MAX_ITERATIONS = 12` 是**子 Agent 的**上限，经 `setBudgetSupplier` 注入，两者常被混为一谈。

所以默认生效的防护是**停滞检测**：判据不是「跑了多少轮」，而是最近若干轮的工具调用签名是否构成长度 1~`MAX_STAGNATION_PERIOD`(=3) 的重复循环节，且循环节重复了 `stagnationWindow`(默认 3) 次。周期 1 = 连续 N 轮完全相同，周期 2 抓 `A→B→A→B` 交替，周期 3 抓三步循环。签名 = 工具名 + **JSON 规范化后**的参数（递归按键排序，消除键序与空白差异）；模型某轮不调工具时记哨兵 `<no-tools>` 而不是清空窗口，否则「调用 → 解释两句 → 再调用」这种边说边重试的循环永远攒不满。

这样 20 轮各不相同的正经任务不构成周期、永不触发，而从第 3 轮开始打转的第 6 轮就被抓到。

**首次命中不直接杀**：两条路径都先调 `consumeStagnationNudge()` 往历史追加一条提醒（actor 标签 `stagnation_nudge`）并清空签名窗口，每次 run 只提醒一次，再次攒满才走 `finalizePartialResult()`。误杀比漏杀贵——正常的重试和轮询不该被当成死循环。`check()` 的契约不变，仍在停滞时返回 `STAGNATION_DETECTED`，nudge 由调用点显式消费。

### 收尾闸门（`agent/CompletionGate.java`）

**「本轮没有 tool_calls」不再直接等于退出。** 这个判据本身站得住——协议层就是这么表达「我说完了」的——但它一个信号扛了两个语义：*模型认为自己不需要工具了* 和 *任务确实完成了*。分叉时（放弃了但说得圆满、幻觉完成、工具调用丢了、压根没看见工具）老行为直接 return，没有任何东西接着。

闸门插在两条路径 return 之前，只看本次 run 的既成事实，不额外调模型。四条规则按优先级：

| 规则 | 触发 | 默认 |
|------|------|------|
| `EMPTY_RESPONSE` | 正文空 + 无工具调用（流式中断，或 tool_call 分片缺 id 被 `buildToolCalls()` 丢弃） | 开 |
| `TEXTUAL_TOOL_CALL` | 整段正文就是一个 JSON 且命中已注册工具名 —— 模型没走工具通道 | 开 |
| `UNVERIFIED_CLAIM` | 声称「已修改 / 测试通过」但整个 run 没调过写入或执行工具 | 开 |
| `SELF_CHECK` | 收尾前追加一轮自检 | **关**（每次收尾多一次 LLM 调用，「你好」也不例外） |

**闸门拦下的那一轮必须 `budget.recordToolCalls(null)`。** 这是 `<no-tools>` 哨兵唯一的来源——之前它是死代码，因为无工具轮直接就退出了。闸门自己会退化成「我完成了」→「还没」→「好的，我完成了」的纯文本对打，全程零工具调用，不记哨兵的话签名窗口停在闸门介入之前，怎么打转都攒不满周期。两道刹车分工：闸门管「该不该放行」，停滞检测管「是不是在原地打转」。

双层上限防闸门自己失控：每条规则每 run 一次，总干预次数 `-Dpaicli.react.completion.gate.max`（默认 3）。`-Dpaicli.react.completion.gate=off` 整体退回老行为，`-Dpaicli.react.completion.gate.selfcheck=on` 开自检。只读路径（子 Agent，以及 `/plan` 的规划阶段——`RunScope` 带白名单时）用 `readOnlyFromSystemProperties()`（无 `UNVERIFIED_CLAIM`、无自检）。

两个容易改错的点：**校验工具名要用全量注册表不是本轮曝光**（子 Agent 只曝光只读白名单，模型把白名单外的调用写成正文时同样该拦）；**`invokedToolNames()` 记的是发起不是执行成功**，HITL 拒绝的调用也算，调用过任何 `mcp__*` 时 `UNVERIFIED_CLAIM` 整个放行（动态注册，本地判断不了它改不改文件）。

**闸门提示必须让最后一条回复能独立成立。** Runtime API、微信、评测只交付最后一条回复。2026-10-12 第三层评测踩过：讲停滞检测的回答转述提示词「已完成/已验证/未完成」被 `UNVERIFIED_CLAIM` 拦下，模型把提示当成用户质疑，跑 `mvn test` 自证，交出去的只剩一段答辩。所以现在提示开头写明是程序自动发出的，要求把完整回答重写一遍；引号里、带否定项的斜杠状态清单里（否定项含「阻塞」）、条件分句里、同一分句前面带具体日期的（「2026-10-13 已删除」是讲历史）「已修改 / 已验证」不算声称。后两项是 2026-10-19 第三层评测又误拦两次后补的。别为了「更严」把这些删掉。

### 工具集

工具结果有全局兜底：`executeToolOutput()` 出口截到 `MAX_TOOL_RESULT_CHARS`(80000) 并提示模型"已截断"。别改成逐个工具补——`mcp__*` 动态注册没法逐个管。`list_dir` 300 条，`read_file` 单次最多 2000 行 / 40000 字符，超出截断并提示 `offset=N` 续读——没有读全文的分支。

内置 11 个核心工具：`read_file` / `write_file` / `edit_file` / `list_dir` / `glob_files` / `grep_code` / `execute_command` / `create_project` / `web_search` / `web_fetch` / `revert_turn`，另有 `load_skill` / `save_memory` / `recall_memory` / `browser_*`。MCP 工具动态注册为 `mcp__{server}__{tool}`。

`edit_file`（2026-10-15 起）按原文精确替换：`old_string` 必须恰好出现一次，否则报错并列出出现在哪几行，`replace_all=true` 才全部替换；整份是 CRLF 的文件会把换行对齐后再匹配，改完仍是 CRLF。改已有文件走它，`write_file` 只管新建和整体重写——以前只有 `write_file`，改一行也要整份重写，`read_file` 一次读不全的大文件没重读到的部分会被写坏。**同一批里只要有写文件调用（`write_file` / `edit_file` / `create_project` / `revert_turn`），`executeTools()` 就整批按原顺序串行执行**：两个写入并行时都基于旧内容改，后写的覆盖先写的，两次却都报成功；一个写入和读文件、跑测试并行时，后者看到的是改之前的内容（2026-10-22 从「两个以上写入」放宽到「有写入」）。`edit_file` 在审批、审计、路径预检、收尾闸门、微信策略里和 `write_file` 同等对待（5MB 上限按替换后的内容在执行时检查），`EditFileToolTest` 守这些规矩。

`spawn_agent` 和 `recall_memory` 都是条件注册，但注入点不同，导致可用范围不同：

- `recall_memory` 由 **Agent 构造器**注入（`Agent.java:132`），只要建了 Agent 就有；裸 `new ToolRegistry()`（测试里常见）没有它。
- `spawn_agent` 只在 **交互式启动路径**注入（`InteractiveSession.java:209`）。所以**微信通道 / Runtime API / TUI / headless 都拿不到它**——那不是 bug，是没接线。要在这些入口启用，得在各自的启动路径上也调 `setSubAgentSpawner`。

没注入时工具不出现在 `getToolDefinitions()` 里，模型看不见就不会调用，不需要在提示词里解释「此工具当前不可用」。它派一个 `AgentRole.EXPLORER` 子 Agent，工具白名单硬编码为 `read_file` / `list_dir` / `glob_files` / `grep_code`——**不含 `spawn_agent` 本身，递归防护只靠这个白名单，没有深度计数器**。子 Agent 与主 Agent 共享同一个 ToolRegistry（PathGuard 照常生效），但有独立 `conversationHistory`，中间过程不回流，只返回摘要。**「不回流」指的是不进主 Agent 的上下文，不等于不给人看**：交互式路径通过 `ReadOnlyExplorer.setOutputSupplier(renderer::stream)` 把执行过程（思考、工具调用、输出）打到终端，非交互入口（微信 / Runtime API / headless / 测试）保持静默空流。打印不改变返回值，交付物仍然只有摘要。硬轮数上限 12。

子 Agent 可以跑在和主 Agent 不同的模型上：`/config subagent --provider glm --model glm-4.5-air` 写进 `config.json` 的 `subAgent` 段，`ConfigCommands.resolveSubAgentClient()` 每次派生时重新解析（改完下次即生效）。provider 与 model 都填了才启用，构造失败静默回退主模型。`--base-url` 单独可配，用于同一 provider 有多条计费通道的情况——`GLMClient` 默认把非 `glm-5v*` 的模型路由到 Coding Plan 端点，走标准推理端点的资源包需要显式指定 `https://open.bigmodel.cn/api/paas/v4`。

代码库理解走实时探索：`glob_files` 找候选 → `grep_code` 精确定位（优先本机 ripgrep，无则回退 Java 扫描）→ `read_file` 按行段读取。**没有向量检索**——RAG（`search_code` / `/index` / `/search` / `/graph` / `rag` 包）已于 2026-08-31 整体下线，索引天然滞后于代码且与实时探索职责重叠。

### Provider 层

`llm/LlmClientFactory.java` 按 provider 名分发，多数继承 `AbstractOpenAiCompatibleClient`：`glm` / `deepseek` / `step` / `kimi` / `freellmapi` / `xfyun` / `agnes`。工厂支持别名归一（`moonshot`→`kimi`、`iflytek`→`xfyun`、`claude`→`anthropic` 等），未配置默认 provider 时按固定顺序探测第一个有 Key 的。

Provider 相关的坑：

- **DeepSeek / Kimi thinking 模式**：assistant tool-call 消息的 `reasoning_content` 必须随下一轮请求带回历史；其他 provider 只写日志 / 展示。
- **GLM-5.3 强制思考**：`thinking.type=disabled` 在标准端点返回 400（code 1210），在 Coding Plan 端点不报错但仍会少量思考。思考深度用顶层 `reasoning_effort`，只收 `low` / `high` / `max`（默认 `max`，`medium` 也是 400），GLM-5.2 起才有这个字段。`/thinking off` 在 5.3 上改发 `low`，见 `GLMClient.customizeRequestBody()`。
- **DeepSeek SSE 强制 HTTP/1.1**，规避部分网关把 HTTP/2 长流重置成 `stream was reset: INTERNAL_ERROR`。
- **DeepSeek 按纯文本 provider 处理**：`supportsImageInput()` 返回 false，历史里的图片 `ContentPart` 序列化时会替换成文本提示，不能把 `image_url` block 发过去。
- **xfyun**：`model` 必须填服务管控页的 `modelId`，不是公开模型名 / HF 仓库名；微调模型用 `/config provider xfyun --lora-id <resourceId>`，会作为 HTTP header `lora_id` 发出；当前不向上游发送内置工具列表。
- **anthropic**（别名 `claude`）：唯一不走 `AbstractOpenAiCompatibleClient` 的 provider，直接实现 `LlmClient`，依赖官方 `com.anthropic:anthropic-java` SDK。消息层结构性差异集中在 `AnthropicMessageConverter`：`system` 提到顶层字段、`tool_calls`→`tool_use` block（`arguments` 是已解析对象不是字符串）、`role="tool"`→user 消息里的 `tool_result` block，且转换后必须合并相邻同角色消息（`ToolRegistry` 4 并发产生的多条 tool 结果要进同一条 user 消息，否则模型会逐渐放弃并行调用）。`max_tokens` 必填；`claude-opus-5` 不接受 `temperature`/`top_p`/`top_k`；`reasoningContent` 只存纯文本，历史回灌**不**发送 thinking block（与 DeepSeek/Kimi 的规则相反）。详见 `AGENTS.md`。

### Prompt 分层

`prompt/PromptAssembler.java` 按 `PromptMode` 组装。内置 prompt 在 `src/main/resources/prompts/`（`base.md` + `modes/` + `approvals/` + `context/` + `personalities/`），支持 `~/.paicli/prompts/` 和 `.paicli/prompts/` 覆盖。

编码工作方式（先读再改、改完验证、git 克制等）在 `modes/agent.md` 的 `## Working Style`，不在 `base.md`：`base.md` 也会拼进只读子 Agent 的提示词，它改不了文件。`base.md` 不逐个列工具（2026-10-19 删掉：工具定义随请求单独发送，列表还漏了 `load_skill` 和浏览器工具）。Runtime Context 的环境信息（操作系统、项目根、git、模型）来自 `EnvironmentInfo`，**git 状态只在进程里取一次**——system prompt 每次 run 都重建、排在缓存前缀最前面，别改成每轮重取。长期记忆索引同理（2026-10-22 起，`MemoryIndexSnapshot`）：一段对话只生成一次，中途新增、改过的条目在下一轮写成一条通知（单独的 user 消息，账本 source `memory_update`，`/resume` 回放时跳过）追加在用户输入前面，模型自己 `save_memory` 写的不通知；只在 `/clear`、`/resume`、压缩之后、换模型、发现有条目被删时重新生成。**别改回每轮按当前记忆重新生成**：记忆一变，整段历史的提示词缓存就作废。

`prompt/ProjectMemoryLoader.java` 启动时按序注入 `~/.paicli/PAI.md` → 项目根 `PAI.md` → `.paicli/PAI.md` → `PAI.local.md` → `.paicli/PAI.local.md`，有字符预算上限。

### 渲染层（改交互前必读）

`render/RendererFactory.resolveMode()` 决定形态：`-Dpaicli.renderer` > `PAICLI_RENDERER` 环境变量 > 默认 `inline`；可选 `lanterna`（全屏 TUI）/ `plain`。

硬约定：

- **交互主路径不要新增裸 `System.out.println`**，一律走 `Renderer.stream()`。例外只有 fatal bootstrap / runtime API / legacy TUI 降级。
- 启动顺序必须是 `Terminal → LineReader → Renderer`；inline 首屏通过 `InlineRenderer.installStartupScreen(...)` 挂到 `LineReader.CALLBACK_INIT`，不能在 `readLine` 前裸写 stdout，否则 logo 会被首次重绘滚出可视区。
- `BottomStatusBar` 由 JLine `Status` 托管滚动区域，不要手写 `\n` / `moveUp` / `CLEAR_TO_EOS`，也不要在输入前把光标绝对定位到 dock 上方——屏幕没填满时（启动、`/clear` 后）会在首屏上方留出一大段空白，2026-10-12 刚删掉。
- 行内折叠有阈值：`FoldPolicy` 默认超过 200 行才折，短代码块/单个工具调用直接铺开。`-Dpaicli.inline.fold.min.lines=N`（0 = 一律折叠，很大 = 从不折叠）。
- live thinking 区只能清理自己刚打印的几行，不能用独立 `Display.update()` / `CLEAR_TO_EOS` 向上覆盖 transcript。它也是工具执行期间（`Running web_search... 12s`）和自动压缩时的转圈；**显示期间往终端写东西必须走 `writeAboveActivity()`，交互式输出（审批、palette）前后 `suspendActivity()` / `resumeActivity()`**，否则下一次擦除会把刚写的内容抹掉。锁顺序 transcriptLock → 活动区 → out。
- 状态栏 `ctx` = 仍会带入下一轮请求的上下文估算；`in/out/cache` = 最近一次任务的 LLM 调用统计。**两者语义不同，不要混用。**

### MCP

客户端是 **dual-era**：连接先发 `server/discover` 探测,谈成走 modern(`2026-07-28`,**无 initialize 握手**,版本与身份随每个请求的 `_meta` 走),失败回落 legacy(`2025-03-26` 握手)。判据是错误的种类:`-32022` 说明对面是 modern server 只是版本没谈拢,要从 `data.supported` 挑一个继续 modern,**不能**回落;`-32601` 之类或超时才是 legacy。别改成只实现 modern——规范里「modern 客户端 + legacy server」是明确失败的。modern 下 `_meta` 由 `McpClient.request()` 统一注入,新方法必须走这个出口。探测超时默认 5 秒(`paicli.mcp.discover.timeout.seconds`)。

配置合并用户级 `~/.paicli/mcp.json` 与项目级 `.paicli/mcp.json`；`${VAR}` 可取系统环境变量、系统属性、项目 `.env`、用户 `~/.env`。检测到 `STEP_API_KEY` 时自动内置 `step_search` 远程 MCP（显式同名配置优先）。

启动期 MCP 不阻塞首屏：最多等 8 秒（`PAICLI_MCP_STARTUP_WAIT_SECONDS` / `-Dpaicli.mcp.startup.wait.seconds`），超时后保留 `STARTING` 并后台继续初始化。

## 改代码时的联动规则

改行为必须同步 `AGENTS.md` / `README.md`，`ROADMAP.md` 仅在交付状态变化时更新。

| 改动 | 必须一起改 |
|------|------------|
| 命令入口 | `CliCommandParser.CommandType` 枚举 + `parse()` **和** `InteractiveSession.handleCommand()` 的 switch **和** `SlashCommandCatalog.slashCommandHints()`（漏第三处 = 命令能跑但补全/palette 里看不见）+ 测试 + `README.md` + `AGENTS.md`；命令逻辑超过几行就放进对应的 `*Commands` 类，别往 `InteractiveSession` 里堆 |
| Plan 审阅交互 | `TerminalInput.createPlanReviewHandler()` + `PlanReviewInputParser.java` + 测试 + 手工验证（含 raw mode 和回退路径） |
| 工具集 | `ToolRegistry.java` + Agent/SubAgent 提示词 + 文档；新工具是只读的，考虑要不要进 `PlanModeRunner.PLANNING_TOOLS` |
| 模型 / 接口 | 对应 `*Client.java` + `LlmClientFactory.java` + `.env.example` + 文档 |
| Web / 搜索 | `web/` + `ToolRegistry` + `.env.example` + 文档 + 测试 |
| Memory | `MemoryManager` + `LongTermMemory` + `MemoryIndexBuilder` + `TokenBudget` + 测试 + 文档 |
| 循环退出 / 安全阀 | `AgentBudget` + `CompletionGate` + Agent/SubAgent 两处 nudge 消费点**和**两处闸门调用点 + 测试 + 文档（两条路径必须对称） |
| HITL / 策略 | `policy/` + `ToolRegistry` + `HitlToolRegistry` + 提示词 + `.env.example` + 文档 + 测试 |
| MCP | `mcp/` + `ToolRegistry` + HITL + `AuditLog` + 提示词 + 文档 + 测试 |
| Hooks | `hook/` + `ToolRegistry.runInvocation()` + `StopHookGate` 在 Agent / SubAgent 的两处调用点（对称）+ `PlanModeRunner.EXECUTION_SCOPE` + 三个入口的加载 + `prompts/hooks/` + 测试 + 文档 |

## 其他关键约束

- **记忆**：模型判断信息具有跨会话价值时，可主动调用 `save_memory`，不要求用户明确说“保存”或“记住”；`/save` 可手动触发保存。只存跨会话有用的稳定信息，默认项目级作用域，继续遵守类型、范围和去重规则。另有独立的浏览器提示规则：`Agent.run()` 每轮都会调用 `storeExplicitBrowserMemoryHint`：用户这句话里同时有明确的保存意图（「记住」「记一下」「以后记得」……）和浏览器登录复用的说法时，由代码按关键词（不经过模型判断、也不走 `/save`）写一条 **global** 作用域的记忆，域名取这段对话里用户亲手提交的原文中的最后一个 URL（2026-10-22 起；之前扫历史里全部 user 消息，会捡到 @ 展开的文件内容和记忆变化通知里的 URL）。这条代码规则的触发条件不限制模型主动调用 `save_memory`。检索走「索引 + `recall_memory` 按需取全文」，由模型判断相关性，不做关键词打分预筛（`MemoryIndexBuilder`）。`PAI.md` 管团队共享规则，不要把一次性协作经验写进去。
- **只有一道压缩**：`ConversationHistoryCompactor` 压 `conversationHistory`，也就是真正发给 LLM 的消息列表。**system 消息一条都不进摘要区**——受保护前缀是开头连续的全部 system（不是只看 index 0），夹在中间的会被提到摘要之前并打 warn；刷新 system prompt 走 `installSystemPrompt()` 而不是裸 `set(0, …)`，后者在不变量被破坏时会静默吃掉 index 0 上的消息（最坏是刚压出来的摘要）。自动阈值按 `window - min(20k, window/4)` 只预留最多 20k token 摘要输出空间。超阈值后**先裁剪、不够再摘要**：最近 3 步之前、超过 4000 字符的工具结果裁成开头 2000 + 结尾 1000（按步数保护，不按用户消息数；只在超阈值时裁，平时不动以免打掉提示词缓存），摘要原文里每条工具结果再只截 800 + 400，细节见 `AGENTS.md`，验证跑 `ToolResultPruningTest,ConversationHistoryCompactorTest`。摘要方式由 `-Dpaicli.compaction.summary=mapreduce|full` 选，默认 `mapreduce`：拼成文字后超过 6 万字符时按时间顺序分段摘要再合并（工具调用和结果不拆段，任何一段失败整次作废，下次调模型前再试）；`full` 把旧对话消息原样发出去再追加一条「请总结」，**必须用裁剪之前的消息拼请求**才能命中提示词缓存，失败时退回 `mapreduce`。两种方式重建结构相同、提示词共用同一段保留要求（`RETENTION_RULES`：按十二个小标题分条写，用户约束和待办逐条列、尽量保留原话，放弃的方案、测试结果、边界条件单独写，之前的摘要里仍有效的内容要带进来；2026-10-20 之前是「1-3 段、不要用列表」，当晚先改成八个小标题、再扩到十二个，正文在 `prompts/memory/retention-rules.md`），认不出来的取值按默认处理。原来还有 `truncate`（超过 6 万字符截断、只摘前面，评测里保留的事实约为 `mapreduce` 的一半），2026-10-20 删除，还写着它的配置按认不出来的取值处理；对比评测是 `CompactionSummaryEvalTest`，验证跑 `ConversationHistoryCompactorMapReduceTest,ConversationHistoryCompactorFullModeTest,CompactionScenarioTest,AuditRotationScenarioTest`。曾经并存的短期记忆「记事本」及其 `ContextCompressor` 已于 2026-09-07 删除——它是模型看不见的副本，压它不减少任何 input token。
- **微信通道无审批面板**：必须走非交互式默认拒绝策略（`WechatPolicyDecider`）——只读工具默认允许，**`write_file` / `edit_file` / `create_project` 也放行**（靠 workspace `PathGuard` 兜底，不是靠审批），`execute_command` 精确命中白名单，`mcp__*` 命中 MCP 白名单，`revert_turn` 和浏览器会话切换默认拒绝，其余工具不在允许清单内一律拒绝。写入那一档以前漏写在这里，`AGENTS.md` 是对的。
- **Plan 审阅按键**：`Enter` 执行 / `ESC` 取消 / `I` 补充重规划；方向键不能被误判为 ESC。计划全文在规划阶段已经流式打印，审阅只问这三个选择，没有 `Ctrl+O` 展开了。规划回复以 `【待确认】` 结尾时（模型在提问）不弹审阅，等用户在输入框回答。
- **退出与取消**：提示符处 Ctrl+C 连击两次退出（`TerminalInput.classifyInterrupt()`，缓冲区非空时只清空输入，不计连击），Ctrl+D 一次退出。任务执行中 ESC 是优雅取消，Ctrl+C 走 SIGINT 硬杀——后者靠 `paicli-terminal-restore` shutdown hook 恢复终端属性，别删。ESC 之后：最多等工作线程 3 秒再回提示符，等不到就 `Agent.abandonInterruptedRun()` 作废这一轮；历史里补齐工具结果并追加中断标记；作废轮次的写入按编号丢弃。细节和约束见 `AGENTS.md`，验证跑 `AgentInterruptTest,MainCancelWaitTest,ConversationLedgerTest`。
- **浏览器**：已知 URL 先 `web_fetch`，SPA / 防爬墙才 fallback 到 Chrome DevTools MCP；读取优先 `take_snapshot` 而非 `take_screenshot`；公开页面不要提前切 shared 模式。
- **评测**：第一层（确定性判定）见 `docs/eval-layer1.md`，第二层（成本 / 效率 / 健康度）见 `docs/eval-layer2.md`，跑第一层就自动产出第二层；第三层（LLM-as-a-Judge，开放题）见 `docs/eval-layer3.md`，入口是 `Layer3JudgeTest`。第三层有两条铁律：**裁判不能和被测同一个模型**（自判会产出看起来很专业的假分数，撞上时直接跳过，没有降级开关），**校准不过就不跑正题**（`@Order(1)` 强制）。第二层**只报告不让构建失败**，且 `repeats` 至少 3 才读得出信号——实测同题连跑两次 token 能差 90%。`Layer1EvalTest` 要 `-Dpaicli.eval=true` 才跑、真花钱、不进 `-Pquick`；`EvalDatasetTest` 免费且必须留在日常回归里，它守的是「答案键有没有随代码改坏」。**改了 `locate-cases.json` 里锚点所在的代码，先跑 `EvalDatasetTest`**，`ROTTED` 是数据集过期不是模型退化，两者混进一个数字就都治不了。`temperature` 在本仓库是死配置（没有 client 读它），所以评测靠重复采样取多数压方差，单次结果不作数。
- **不提交** `.env` / 真实 API Key / `target/` 产物。
- **仓库根的 `demo/` `demo-*/` `landing/` `ppt/` `poster/` `output/` `img/` `tools/` 是演示与物料产物，不参与构建**（根 `pom.xml` 无 `<modules>`）。`demo/` 自带独立 pom，别在里面跑根项目的命令。

## 未交付边界

以下在 `ROADMAP.md` 但**尚未交付**：容器 / VM 沙箱、MCP OAuth、MCP sampling、MCP server 自动重启。（`execute_command` 的进程级沙箱 macOS 上 2026-10-15、Linux 上 2026-11-10 交付；Windows 上命令仍然直接执行。）

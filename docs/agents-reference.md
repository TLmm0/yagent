# AGENTS Reference: Detailed Feature Behavior

This document contains detailed feature behavior descriptions, configuration reading orders, and implementation notes that were previously in `AGENTS.md`. Consult this when working on specific modules.

For the primary entry point, see `/AGENTS.md`.

---

## Configuration Reading Orders

### API Key

1. `~/.paicli/config.json` 中对应 provider 的 `apiKey`
2. 环境变量：`GLM_API_KEY` / `DEEPSEEK_API_KEY` / `STEP_API_KEY` / `KIMI_API_KEY` / `FREELLMAPI_API_KEY` / `XFYUN_MAAS_API_KEY` / `AGNES_API_KEY`（Kimi 兼容 `MOONSHOT_API_KEY`，讯飞 MaaS 兼容 `XFYUN_API_KEY`）
3. 仓库当前目录下的 `.env`
4. 用户主目录下的 `.env`

### Persistence Locations

| 数据 | 默认路径 | 覆盖方式 |
|------|----------|----------|
| 长期记忆 | `~/.paicli/memory/long_term_memory.json` | `-Dpaicli.memory.dir` |
| 项目级记忆 | `PAI.md` / `.paicli/PAI.md` / `PAI.local.md` | 用户级稳定偏好：`~/.paicli/PAI.md` |
| 原始会话账本 | `~/.paicli/history/raw/session-*.jsonl` | 每个进程会话自动生成 |
| RAG 索引 | `~/.paicli/rag/codebase.db` | `-Dpaicli.rag.dir` |
| 审计日志 | `~/.paicli/audit/audit-YYYY-MM-DD.jsonl` | `PAICLI_AUDIT_DIR` / `-Dpaicli.audit.dir` |
| Side-Git 快照 | `~/.paicli/snapshots/<project_hash>/<worktree_hash>/.git` | `PAICLI_SNAPSHOT_DIR` / `-Dpaicli.snapshot.dir` |
| 后台任务 | `~/.paicli/tasks/tasks.db` | — |
| Better Harness 报告 | `<project>/.paicli/better-harness/<run-id>/` | `/better-harness --inline` 禁止写文件 |

### Snapshot Config

系统属性 > 环境变量 > 默认值：`paicli.snapshot.enabled`(true) / `paicli.snapshot.max`(50) / `paicli.snapshot.excludes`(.git,.paicli/snapshots,target,node_modules,dist,.idea,*.class,*.jar) / `paicli.snapshot.dir`(~/.paicli/snapshots)

### Embedding Config

环境变量 > 系统属性 > 默认值：`EMBEDDING_PROVIDER`(ollama) / `EMBEDDING_MODEL`(nomic-embed-text:latest) / `EMBEDDING_BASE_URL`(http://localhost:11434)

### Log Config

系统属性 > 环境变量/.env > 默认值：`PAICLI_LOG_DIR`(~/.paicli/logs) / `PAICLI_LOG_LEVEL`(INFO) / `PAICLI_LOG_MAX_HISTORY`(7) / `PAICLI_LOG_MAX_FILE_SIZE`(10MB) / `PAICLI_LOG_TOTAL_SIZE_CAP`(100MB)

### Agent Loop Budget Config

ReAct、Plan 单任务与 SubAgent 共用 `AgentBudget`。系统属性 > `~/.paicli/config.json` 的 `agentBudget` 段 > 默认值：`paicli.react.token.budget`(Integer.MAX_VALUE) / `paicli.react.stagnation.window`(3) / `paicli.react.hard.max.iterations`(不限制)。属性名由 `AgentBudget.PROP_*` 常量定义，`/budget` 命令与启动 `-D` 共用同一组。

设计取舍：交互式 Agent 默认由模型在不再调用工具时自然结束，不设置固定 50 轮天花板；长上下文模型也不再以 80% x window 作为执行硬限。默认安全阀是 stagnation 检测、上下文压缩、取消和 LLM 超时。CI、Runtime API、微信无人值守或严格成本控制场景可用 `-Dpaicli.react.hard.max.iterations=N` 显式设置正整数上限，也可用 `-Dpaicli.react.token.budget=N` 设置 Token 上限；交互式会话里等价的开关是 `/budget iterations <N>` 和 `/budget tokens <N>`，`off` 关闭，改动写入 `config.json` 且下一条任务即生效。任一预算命中后，执行路径都会关闭工具并额外进行一次最佳努力收尾，以“部分完成”交付已有结果；收尾调用不会重新进入 Agent 循环。Token 显示行 `📊 Token: 已用 X / Y` 的 Y 是软提示，不代表强制限制。

Stagnation 检测的判定：最近若干轮工具调用构成长度 1~3 的重复循环节，且该循环节重复了 `stagnation.window` 次。周期 1 是「连续 N 轮完全相同」（旧行为），周期 2 抓 A→B→A→B 这类交替打转，周期 3 抓三步循环；周期上限由 `AgentBudget.MAX_STAGNATION_PERIOD` 定义，取 3 是因为再长的重复多半是正常的多步骤工作流，继续放大会开始误杀。参与比对的工具参数先做 JSON 规范化（递归按键排序、去掉空白差异），解析失败时退回原始字符串；模型某一轮不调用工具时记一个哨兵签名而不是清空窗口，否则「调用 → 解释两句 → 再调用」这种边说边重试的循环永远攒不满。

首次判定停滞时不直接收尾：两条执行路径（主 Agent，含 /plan 的两个阶段；只读子 Agent）都会先通过 `AgentBudget.consumeStagnationNudge()` 往历史追加一条提醒（actor 标签 `stagnation_nudge`）并清空签名窗口，让模型有机会自己跳出——模型打转多半是没意识到在重复。提醒每次 run 只发一次，之后再次攒满循环节才真正走「禁用工具 + 最佳努力收尾」，最坏情况只多跑 `stagnation.window` 轮。`AgentBudget.check()` 的契约不变，仍在停滞时返回 `STAGNATION_DETECTED`，nudge 由调用点显式消费。

### LLM HTTP Timeout / Retry Config

系统属性 > 默认值：`paicli.llm.connect.timeout.seconds`(60) / `paicli.llm.read.timeout.seconds`(300) / `paicli.llm.write.timeout.seconds`(60) / `paicli.llm.call.timeout.seconds`(600)

SSE 流式下 readTimeout 是两次 read 间最大间隔，GLM-5.3 生成大段 reasoning 时可能长时间静默，所以放宽到 300 秒。
统一重试默认值：`paicli.llm.retry.max-attempts`(3，含首次请求) / `paicli.llm.retry.base-delay.millis`(500) / `paicli.llm.retry.max-delay.millis`(30000)。仅重试 `408`、`429`、`500`、`502`、`503`、`504` 和瞬时连接 / 读取故障，使用指数退避 + jitter，并在上限内尊重 `Retry-After`；`400`、`401` 等确定性错误不重试。SSE 必须看到 `[DONE]` 或非空 `finish_reason` 才视为完整；没有流式消费者时可丢弃半截结果重发，真实消费者已收到 reasoning/content 后禁止自动重放，避免终端出现重复内容。
DeepSeek 流式调用默认使用 HTTP/1.1，避免部分 HTTP/2 网关在长 SSE 响应中重置 stream，表现为 `stream was reset: INTERNAL_ERROR`。
DeepSeek 当前不发送图片输入：`supportsImageInput()` 返回 false，含图片的 `ContentPart` 会在 OpenAI-compatible 请求序列化时替换成文本提示，避免不支持多模态的 DeepSeek API 收到 `image_url` block。

### Web Search Provider Config

1. `SEARCH_PROVIDER` 显式指定 `zhipu` / `serpapi` / `searxng`
2. 未指定时按 Key 自动判断：`GLM_API_KEY` → zhipu / `SERPAPI_KEY` → serpapi / `SEARXNG_URL` → searxng
3. 都没有 → zhipu 占位

各 provider：zhipu(`GLM_API_KEY` + 可选 `ZHIPU_SEARCH_ENGINE`) / serpapi(`SERPAPI_KEY`) / searxng(`SEARXNG_URL`)

provider 之前还有两条 MCP 优先路：Step 3.7 Flash + `mcp__step_search__web_search`（结果是纯文本，不授信 URL）；注册了任意 `mcp__*__web_search_prime`（智谱 Coding Plan 搜索 MCP）时内置 `web_search` 优先走它，`WebSearchPrimeResults` 把它双重编码的 JSON 解析成 `SearchResult`，`link` 字段进 `discoveredUrls` 授信；模型直接调这个 MCP 时同样授信。MCP 报错、格式不对（解析返回 null）或 15 秒内没响应才退回 provider，确实没搜到（空数组）不退回。退回之后 5 分钟内的 `web_search` 直接走 provider，不再先等它一轮；`/mcp restart` 重新注册这个工具时冷却立即结束（2026-10-18 起：之前它间歇性不响应时每次都要等满 MCP 的 60 秒，屏幕上整整一分钟没动静）。等待上限和冷却时长分别是 `-Dpaicli.search.prime.timeout.seconds` / `-Dpaicli.search.prime.cooldown.seconds`。**冷却别改成整个会话不再试**：只订了 Coding Plan 的账户走 provider 是 1113 余额不足，一次偶发超时就会让之后所有搜索失败。模型直接调这个 MCP 工具时不受这两条约束，仍是 MCP 通用的 60 秒。内置路径调用 MCP 时绕过 HITL（参数固定的只读搜索）。

### Web Fetch Security (NetworkPolicy)

scheme 白名单(http/https) / 主机黑名单(localhost/loopback/link-local/site-local) / 响应体上限 5MB / 超时 30s / 限流 30次/60s

### MCP Config

1. 用户级：`~/.paicli/mcp.json`
2. 项目级：`.paicli/mcp.json`
3. 按 server 名 merge，项目级覆盖用户级

格式兼容 Claude Code：`command` + `args` = stdio，`url` + `headers` = Streamable HTTP。内置变量：`${PROJECT_DIR}`、`${HOME}`；其他 `${VAR}` 从系统环境变量、系统属性、项目 `.env`、用户 `~/.env` 读取。
检测到 `STEP_API_KEY` 时自动内置 `step_search` 远程 MCP（显式同名配置优先），用于 Step 3.7 Flash 的 `web_search` / `web_fetch` 优先代理。

### Hooks Config

1. 用户级：`~/.paicli/hooks.json`
2. 项目级：`.paicli/hooks.json`
3. 两份都加载，不按名字合并：同一事件下用户级的 hook 先跑、项目级后跑；两个路径是同一个文件时（在 home 目录下启动）只读一次

格式兼容 Claude Code settings 里的 `hooks` 段（`{"hooks": {"PreToolUse": [{"matcher": "...", "hooks": [{"type": "command", "command": "...", "timeout": 30}]}]}}`），没有外层 `hooks` 时整个对象当事件表。不做 `${VAR}` 展开，命令交给 `bash -c`，环境变量由 bash 展开。启动时读一次，交互式、`serve --http`、微信三个入口各自用 `HookRunner.load(home, 项目根)` 加载。写错的条目跳过并在启动提示和 `/hooks` 里列出。`-Dpaicli.hooks=off` 整体关闭，`-Dpaicli.hooks.stop.max` 调 Stop 的继续次数上限（默认 3）。行为见 `AGENTS.md`「Hooks」。

---

## Detailed Feature Behavior

### ReAct Mode

- 主入口：`Agent.java`
- 退出条件由 LLM 自决（不返回 tool_calls 即结束）
- `AgentBudget` 默认不限制 ReAct、Plan 单任务和 SubAgent 的迭代轮数；显式 token / 轮数预算或连续 3 轮相同调用命中后，禁用工具并做一次部分结果收尾
- `spawn_agent` 派生的 `EXPLORER` 子 Agent 是例外：`ReadOnlyExplorer` 通过 `SubAgent.setBudgetSupplier()` 显式给它 12 轮硬上限，防止只读探索无限发散
- 流式输出 reasoning_content + content；inline ReAct 用固定高度 live thinking 区动态预览 reasoning，同一次输入只把完整 reasoning 引用块落到 transcript 一次；live 区只允许清理自己占用的行，避免覆盖旧输出
- inline 流式回答用低调 `▪` 标记起始，不再输出强标题；plain / 非流式兜底仍可使用传统 reasoning + answer 文本
- `TerminalMarkdownRenderer` 渲染 Markdown 表格时按终端列宽分配列宽，长内容在单元格内部换行；CJK 字符按显示宽度计算，避免表格行被终端自动折断后错位

### Long Context Engineering

- `ContextProfile` 计算 short/balanced/long 模式
- GLM-5.3: 200k / DeepSeek V4: 1M / Agnes: 1M / StepFun: 256k / Kimi K2.6: 256k / FreeLLMAPI: 128k
- long 模式(>=100k)：跳过 Memory 自动摘要，search_code 语义辅助 topK=20，MCP resources 自动索引；精确代码定位仍优先实时 glob/grep/read
- prompt caching：能力声明 + cached usage 解析
- 自动压缩只预留最多 20k token 摘要输出空间：`window - min(20k, window/4)`；200k 窗口在 180k 触发，1M 窗口在 980k 触发，小窗口会按比例缩小预留。

### Memory System

- 只有一道压缩：`ConversationHistoryCompactor` 压 `conversationHistory`（真正发给 LLM 的消息）
- 压缩先裁剪、不够再摘要：超阈值时先把最近 3 步之前、超过 4000 字符的工具结果裁成开头 2000 + 结尾 1000（不调模型），裁完低于阈值就不摘要；摘要时每条工具结果只截开头 800 + 结尾 400 拼进摘要原文
- 摘要方式 `-Dpaicli.compaction.summary=mapreduce|full`（或环境变量 `PAICLI_COMPACTION_SUMMARY`），默认 `mapreduce`，认不出来的取值按默认处理：拼成文字后超上限时按时间顺序分段（每段 ≥ 6 万字符、最多 16 段）各段同时摘要（段数即并发数）后合并，调用次数为「段数 + 1」，一步不拆、任何一段失败整次作废；`full` 把旧对话消息原样发出去再追加一条「请总结」，用裁剪之前的消息拼请求以命中提示词缓存，失败时退回 `mapreduce`。原来的 `truncate`（超过 6 万字符截断、只摘前面）2026-10-20 删除
- 切割在 user message 边界，保留最近 3 个 user 起算的尾部
- 两条路径（ReAct 主 Agent，含 /plan；SubAgent）都接入
- 曾经并存的短期记忆「记事本」及其 `ContextCompressor` 已于 2026-09-07 删除：它与 conversationHistory 并行维护、没有任何一条路通向模型，压缩它不减少 input token 却要花真实 LLM 调用。其配套的 `extractFacts()`（对话 → 自动提取事实入长期记忆）零调用方，一并删除；当前由模型按信息的跨会话价值主动调用 `save_memory`
- `/compact` 可手动压缩当前 ReAct conversationHistory，不等待 token 阈值触发，保留最近 1 个 user 轮次；Plan/SubAgent 仍只走调 LLM 前的自动压缩
- `ConversationLedger` 与可变 conversationHistory 解耦：默认 CLI 的 ReAct 与 Plan 共享一个 append-only JSONL。每行带 schemaVersion / sessionId / sequence / timestamp / event / mode / actor / source，并保留完整 `LlmClient.Message`；最终响应的 reasoning 也只在账本中完整保留，不改变 provider 的发送视图语义
- `/clear`、历史图片 payload 裁剪和 conversationHistory 压缩只能追加 boundary event，不能覆盖或删除账本旧行。原始工具参数、工具结果和图片 payload 可能敏感；POSIX 下 `history/raw` 为 0700、账本文件为 0600
- 长期记忆检索：`MemoryIndexBuilder` 把全部可见记忆的索引（id + 内容或摘要）注入 system prompt，相关性由模型判断，需要全文时调 `recall_memory`（ids 模式取全文 / query 模式给被预算截断的条目兜底）。短条目 ≤60 token 整条内联，模型不必再调工具
- 索引排序就是保留优先级（超出预算从末尾截）：user / feedback 偏好 → project / reference 事实；同一类里当前项目在前，再按最后修改时间新的在前。`/save` 与浏览器登录态自动写入不带类型，按 project 事实排
- 索引一段对话只生成一次（`MemoryIndexSnapshot`）：中途新增、改过的条目在下一轮写成通知（单独的 user 消息，账本 source `memory_update`，`/resume` 回放跳过），模型自己 `save_memory` 写的不通知；`/clear`、`/resume`、压缩之后、换模型、发现删除时重新生成。system prompt 在缓存前缀最前面，每轮按当前记忆重生成会让记忆一变整段历史的提示词缓存就作废
- 索引不做关键词预筛：老的 `MemoryRetriever` 按 `keywordScore × timeDecay` 打分，`matchedWords == 0` 直接返回 0，查询词与记忆用词零重叠时永远召回不到。2026-09-07 换掉，同时消掉了衰减 bug、衰减公式套长期记忆的概念错配、预算截断用 break 浪费预算这三个已知问题
- `save_memory` 可选 `summary` 参数：给了就用作索引行，比按字符截断内容准；老记忆没有这个字段照常工作
- 模型判断信息具有跨会话价值时，可主动调用 `save_memory` 保存长期记忆，不要求用户明确说“保存”或“记住”；`/save` 仍可手动触发保存
- 长期记忆只保存跨会话稳定事实，不保存临时指令；默认项目级作用域，跨项目通用偏好才用 global
- 长期记忆去重以 `type + scope + project` 为边界，内容使用确定性的 Unicode/格式规范化和保守语法助词近似匹配；不同数字、代码符号或实质内容不会自动覆盖，当前不做事实冲突消解
- 长期记忆管理命令：`/memory list`、`/memory search <关键词>`、`/memory delete <id>`、`/memory clear`
- `PAI.md` 不是 `/save` 长期记忆：它是启动时注入 system prompt 的项目指令文件，适合团队共享、长期稳定、可进 git 的规则
- 加载顺序：`~/.paicli/PAI.md` → `PAI.md` → `.paicli/PAI.md` → `PAI.local.md` → `.paicli/PAI.local.md`
- `PAI.md` 中独占一行的 `@relative/path.md` 会被展开；导入路径必须留在用户配置目录或项目根内，总注入内容按预算截断
- `/init` 生成精简 `PAI.md`，只写 commands / project positioning / architecture / pitfalls / don'ts；已有文件默认不覆盖，`/init --force` 重写

### 只读探索子 Agent

- 单角色：`AgentRole.EXPLORER`，由 `spawn_agent` 工具经 `ReadOnlyExplorer` 派生
- 工具白名单 `read_file` / `list_dir` / `glob_files` / `grep_code`，不含 `spawn_agent` 本身（递归防护）
- 硬轮数上限 12，命中后照常做部分结果收尾
- SubAgent IOException 返回 ERROR 类型
- 与主 Agent 共享 ToolRegistry，PathGuard / 审计日志照常生效；上下文独立，只回传摘要
- Multi-Agent 编排（`/team` + AgentOrchestrator，Planner/Worker/Reviewer 三角色）已于 2026-09-06 下线，详见 `README.md` 第五期

### HITL System

- 危险工具：write_file(中) / edit_file(中) / execute_command(高) / create_project(中) / revert_turn(高) / browser_connect(中)
- 审批选项：y(批准) / a(全部放行) / n(拒绝) / s(跳过) / m(修改参数)
- fail-safe：连续 5 次无效输入判为 REJECTED
- 并发：requestApproval 整体 synchronized

### HITL Enhancement (Policy Layer)

- `PathGuard`：路径限定在项目根内（绝对路径外逃 / `..` 穿越 / 符号链接逃逸）
- `CommandGuard`：fast-fail 黑名单（sudo/rm -rf/mkfs/dd/fork bomb/curl|sh 等）
- `ResourceLimit`：write_file / edit_file 5MB（edit_file 按替换后的内容算）/ execute_command 60s + 8KB 输出
- `AuditLog`：JSONL 字段 timestamp/tool/args/outcome/reason/approver/durationMs
- 拦截顺序：策略预检 → HitlToolRegistry → ToolRegistry → 策略层。用户无法批准策略拒绝的请求，注定被拒的调用也不会弹审批（`ToolRegistry.precheckPolicy()`）；执行时按最终参数再查一次
- `CommandSandbox`（macOS 2026-10-15，Linux 2026-11-10）：`execute_command` 在 macOS 上包在 `/usr/bin/sandbox-exec` 里执行，Linux 上包在 bubblewrap 里（`LinuxBubblewrap`，规则对等：只读根 + 可写项目、受保护路径只读挂回、凭据换成 000 空目录 / 空文件、`--unshare-net` 和独立 user/pid/IPC 命名空间；`/tmp` 私有、`/run` 隐藏；不存在的受保护路径由 `SandboxPlaceholders` 放空占位、命令结束删掉；WSL 不启用）。默认全部禁止（基础规则移植自 Codex，`resources/sandbox/`）；只能写项目和临时目录，`.git/hooks` / `.git/config` / `.paicli` / `.vscode` / `PAI.md` / `.env` 不能写；凭据、项目 `.env`、`~/.paicli` 读不到内容；默认断网（含本机端口）；只放行 JVM attach 的 unix socket，沙箱外已有 JVM 的逐个禁掉；JVM 一律 headless。名字含 KEY/SECRET/TOKEN/PASSWORD 的环境变量不传给命令。`escalate=true` 申请沙箱外执行，审批项 `execute_command（沙箱外）`，HITL 关着也问；裸 `ToolRegistry`（微信 / Runtime API）一律拒绝。配置：`PAICLI_SANDBOX` / `PAICLI_SANDBOX_NETWORK` / `PAICLI_SANDBOX_WRITABLE` / `PAICLI_COMMAND_ENV_ALLOW`

### Parallel Tool Execution

- `executeTools()` 固定线程池并行，默认最多 4 个并发
- 返回结果保持原始顺序
- Agent/SubAgent 两条路径都走 executeTools()

### Web Capabilities

- `web_search`：SearchProvider 接口，返回 SearchResult 列表
- `web_fetch`：NetworkPolicy → WebFetcher → HtmlExtractor，SPA/防爬墙返回空正文 + 边界提示
- Prompt 不包含 Freshness Policy，也不对“最新/当前/今天”等关键词做自动 `web_search` 预检。模型只能在顶层用户目标明确时主动选择联网工具；明确“不要联网”始终优先。
- 顶层输入只是裸标题、主题或摘录，且无动作、问题或目标时，当前轮只做澄清，不调用任何工具。模型不得根据标题、记忆或自己的 reasoning 猜测 URL。
- 用户明确要求查找但没有 URL 时，先 `web_search`；`web_fetch` 或 Chrome / MCP 导航 URL 只能来自用户实际提交的顶层原文（不能是 `@path` / MCP resource 展开正文），或同一执行分支由搜索 provider 返回的结构化 `discoveredUrls`。搜索正文、snippet、query 回显、错误提示、`web_fetch` 正文、浏览器导航/快照/网络列表、普通本地工具结果、assistant reasoning、回复文本和 tool arguments 都不能建立 URL provenance；当前 StepSearch MCP 的非结构化文本不会生成凭据。
- `TurnToolPolicy` 是运行时确定性边界，2026-10-14 起只在调用时检查、不按原文猜意图（工具每轮全部曝光）：主 Agent（含 /plan 的两个阶段）和子 Agent 都必须单独传入用户提交原文与展开后的执行内容，可信 URL 只来自提交原文和本分支 `web_search` 的结构化结果，展开内容、任务结果文本、读取结果都不授信。/plan 规划阶段用 `Agent.RunScope` 白名单限定能调用的工具：工具定义照发全量（换列表会让提示词缓存从开头整段失效），`authorize()` 在执行前拒绝白名单外调用（`TOOL_OUT_OF_SCOPE`，2026-10-15 起；之前是删定义、按 `TOOL_NOT_ADVERTISED` 拒绝）。（`forkWithTrustedUrls` / `TrustedUrlContext` 原本服务于 Plan-and-Execute 的 DAG 后继依赖，2026-10-13 起生产代码已不再调用。）shared Chrome 里非 owned 标签页的导航/写入/关闭由 `BrowserGuard` 硬拒绝，`browser_connect` 走 HITL 审批，导航结果的全量 `# Pages` 会在回灌模型前裁成单页回执。策略在 StepSearch、内置 SearchProvider / WebFetcher 和 Chrome / MCP 路由之前执行，拒绝结果不得用 fallback 绕过。
- StepSearch 优先级：通过 `TurnToolPolicy` 后，当前模型 provider=`step` 且 model 以 `step-3.7-flash` 开头，并且自动/显式 `mcp__step_search__web_search` / `mcp__step_search__web_fetch` 已注册时，内置 `web_search` / `web_fetch` 会先代理到 StepSearch MCP；MCP 未就绪或返回不可用结果时回退原实现。
- 本地“当前项目/当前 README/当前文件/当前代码”属于代码库任务，应选择 `glob_files` / `grep_code` / `read_file`，而不是联网工具。
- JS 渲染 fallback 到 Chrome DevTools MCP

### MCP Protocol

- stdio + Streamable HTTP 双 transport
- 工具注册为 `mcp__{server}__{tool}`
- McpSchemaSanitizer 清洗 inputSchema
- 所有 mcp__ 工具默认走 HITL + AuditLog
- resources 双轨：虚拟工具 + @-mention 输入层
- CLI 首屏默认只等待 MCP 启动 8 秒，慢 server 后台继续初始化并保持 `starting`，用 `/mcp` / `/mcp logs <name>` 追踪
- notifications 路由：tools/list_changed → 工具全量替换，resources 变化 → cache 失效

### Chrome DevTools MCP

- 默认 server：chrome-devtools，`npx -y chrome-devtools-mcp@latest --isolated=true`
- `/browser connect`：切到 --autoConnect 复用登录态 Chrome
- `/browser connect <port>`：旧式 CDP 端口路径
- `/browser disconnect`：切回 isolated
- 敏感页面策略：改写型工具必须单步 HITL，不复用全部放行
- shared 模式 close_page 只允许关闭 yagent 创建的 tab

### Skill System

- 内置 `web-access` / `better-harness` / `openspec` / `superpowers`；后两者的官方来源、版本和许可随资源打包，详见 `docs/workflow-skills.md`。
- `SkillRuntime.load(home, workspace)` 为交互式、Runtime API / headless、微信共用；`attachTo` 同时给工具与主 Agent 接 registry / buffer。缓存提取在 JVM 内串行，每次 load 返回独立 buffer；缓存失败报告后继续加载用户/项目技能。
- 微信允许只读 `load_skill`，执行 OpenSpec CLI 仍需命令精确白名单；没有新增插件权限。Superpowers 的实现工作由主 Agent 顺序执行，现有只读探索子 Agent 不能跑实现或测试。
- 交互式 CLI 工作流入口为 `/openspec` / `/superpowers`，阶段、参考文件及提示清单由 `WorkflowCommands` 维护；支持 `/opsx:*` 等别名。帮助、未知阶段、缺失/禁用技能在本地处理；可执行阶段经同一 `runAgentTurn` 交给 Agent，路由模板只扩展模型输入，不扩大 SubmittedInput 授权。Runtime API / 微信仍使用自然语言。
- 三层加载：jar 内置 < 用户级 ~/.paicli/skills/ < 项目级 .paicli/skills/
- frontmatter：name(必填) / description(必填,<=500) / version / author / tags
- system prompt 索引段注入到主 Agent 和子 Agent 两处提示词末尾，上限 20 个 / 4KB
- load_skill 工具把 SKILL.md 正文(5KB 截断)写入 SkillContextBuffer
- Agent / SubAgent 每轮调模型前（LSP 诊断之后）取出 buffer，作为一条 user 消息追加进对话，所以同一次 run 里就能读到正文；run 开头的前置注入只兜底「加载完还没来得及取就结束」的情况
- buffer 一次性消费，同名去重，不设个数上限（正文取出后留在对话历史里，上下文占用归压缩管）
- 附带文件（references/ 等）是第三层：`load_skill(name, file="references/...")` 直接返回文件内容，正文末尾自动列出可读文件；只能读该 skill 自己目录里的文件（拒绝绝对路径、`~`、`..`，按真实路径判软链），单文件 20000 字符截断。`read_file` 读不到 skill 目录（在项目根外）

### Better Harness

- `/better-harness [quick|normal] [--inline]` 是 yagent 原生命令，不调用 Node sidecar
- `BetterHarnessEvidenceCollector` 先冻结三路证据：当前 ConversationLedger 脱敏元数据、Project Harness、Agent Customize
- 三个 specialist 使用同一 LLM 并行调用，但不暴露任何工具；它们只能分析各自证据 lane
- 进度以 5 个确定性工作单元展示：证据冻结 1 个、三个 specialist 各 1 个、Lead 汇总 1 个；并行结果按完成顺序收集，谁先完成谁先刷新活动面板
- 活动面板展示真实完成数、当前阶段、累计耗时和 ESC 取消提示；plain renderer 降级为逐行进度文本，不得用仅按时间增长的百分比冒充完成度
- 最终报告通过 `TerminalMarkdownRenderer` 按 `Renderer.terminalColumns()` 渲染，标题、强调、列表、表格和代码块不得以 Markdown 源码形式直接刷到终端
- lead 只接收三个 specialist 结果，输出结构化 report + findings；Java 负责写 `report.md`、自包含 `report.html` 和 `findings.json`
- 默认不序列化 user/assistant 正文、reasoning、tool 参数/结果、图片、Memory 正文、用户目录配置或 MCP secret
- 当前 session evidence 只覆盖活动 ledger；旧 ledger 尚未具备稳定 workspace identity 时不得混入

### TUI (v16.1 Renderer Architecture)

- 三个实现：InlineRenderer(默认) / LanternaRenderer / PlainRenderer
- 环境变量：`PAICLI_RENDERER=inline|lanterna|plain`
- `PAICLI_TUI=true`(旧) → lanterna + deprecation 提示
- `PAICLI_NO_STATUSBAR=true`：禁用底部状态栏
- `NO_COLOR=1`：禁用 ANSI 颜色
- 当前开屏 Banner 是无右侧盒线边框的简洁布局，避免 ANSI/CJK 字宽导致竖线错位
- InlineRenderer 复用 JLine 4 的编辑能力，默认提示符是 `* `，右提示显示 `message / @path / @image`
- BottomStatusBar 是 JLine `Status` 托管的底部 dock：由 JLine 负责滚动区域和状态行位置，不再手写 `\n`、`moveUp`、`CLEAR_TO_EOS` 或绝对光标行号；dock 上层展示 YOLO/HITL 与 MCP/Skill 摘要，下层展示 model、phase、ctx、token、cost、elapsed 与 cwd。关键字段可用 JLine `AttributedString` 做克制彩色高亮，但纯文本格式和列宽裁剪仍要稳定。`ctx` 只表示当前仍会带入下一轮请求的上下文估算，`in/out/cache` 表示最近任务调用统计。
- `/clear` 清空当前 ReAct conversationHistory 和待注入 SkillContextBuffer，并重建不含上一轮检索记忆的 system prompt；长期记忆条目保留，后续只会按新查询重新检索注入。
- `/compact` 手动压缩当前 ReAct conversationHistory，压缩期间显示动态 activity 面板，成功后刷新底部 ctx；不会清空长期记忆或待注入 SkillContextBuffer。
- `/export` 导出当前 ReAct conversationHistory 为 Markdown 到 `~/.paicli/exports/session-*.md`；包含完整 system prompt，便于检查 LLM 实际接收前的指令，命令不接受路径参数。
- 普通任务和斜杠命令提交后都会以 `>` 暗色整行块回写原始输入，避免 JLine accept 后清掉编辑行导致结果区看不到刚执行的命令
- InlineRenderer 不使用独立 JLine `Display.update()` 维护 thinking 临时区；真实终端验证发现独立 Display 会在 transcript/status 输出后从错误位置向上清屏。当前实现用固定高度 live 区重写自身行，content/tool 边界先清理 live 区再追加 transcript。
- 交互期输出优先走 `Renderer.stream()`；`InteractiveSession`、`PlanModeRunner` 都可接收同一个 renderer 输出流，避免绕过 inline renderer 直接写 stdout
- `CodeIndex` 通过 `ProgressListener` 上报索引开始 / 文件数量 / 进度 / 完成或失败，`/index` 绑定当前 renderer 输出流；内部异常细节写 logger

### LSP Diagnostics (Phase 17)

- write_file / edit_file 成功后对 Java 文件做 JavaParser 语法诊断
- 诊断作为合成 user message 注入下一轮 LLM 请求
- `PAICLI_LSP_ENABLED=false` 关闭

### Git Side-History Snapshot (Phase 18)

- side-git 在 ~/.paicli/snapshots/ 维护独立仓库（JGit，不依赖系统 git）
- pre-turn 同步，post-turn 异步
- revert_turn 纳入 HITL/AuditLog，恢复前先创建 pre-restore 快照

### Prompt Layering (Phase 19)

- 全部内置模型指令模板的管理入口是 `src/main/resources/prompts/README.md`。摘要、收尾检查、计划衔接、上下文注入、Harness、评测裁判原来的 Java 字符串已迁入对应子目录；这些内部指令只读内置资源，命名变量只替换一遍，保留原来的空白和覆盖范围。
- 组装顺序：base → personality → mode → approval → runtime_context → project_context → skills → context_mgmt → handoff
- runtime_context 每轮注入当前日期和系统时区，供相对日期理解使用；主 Agent 另加操作系统、执行命令用的 shell、项目根目录、git 分支和改动数、当前模型（2026-10-19 起，`EnvironmentInfo`）。git 部分每个项目根在进程里只取一次并写明是快照：system prompt 每次 run 都重建，每轮重取 git 状态会让整段对话的提示词缓存每轮失效
- `modes/agent.md` 里有 `## Working Style`（先读再改、缺的是事实就先问、照现有写法、只做要求的事、改完验证、卡住换思路、git 克制、不泄露密钥）和 `## Response Style`；模型不支持工具时去掉 Working Style。「缺的是事实就先问」是 2026-10-19 补的：原来只写了「小事自己定」，评测里模型把替用户编新闻正文也当成小事，编完写进文件，再在回复里请用户补充。第一版只说「不要先编一份写进文件」，复测三次模型都改成先写占位文字或套话、再在回复里说明是占位，所以又写明这一轮不建不改文件，占位也算。`base.md` 不再逐个列工具：工具定义随请求单独发送，再列一遍是重复且会过时
- `base.md` 的 Tool Policy 写明用户说的目录名、相对路径按项目根解析，`usr` / `home` / `etc` 这类和系统目录同名的，项目里有就用项目里的（2026-10-19：评测里模型 `ls -d usr` 已经看到项目里有 `usr/`，还是去数了系统 `/usr`）
- project_context 顺序：`PAI.md` 项目记忆 → 长期记忆索引 → MCP resources 索引
- 覆盖优先级：jar 内置 < 用户级 ~/.paicli/prompts/ < 项目级 .paicli/prompts/
- 必要校验：base.md 和最终 prompt 必须包含 `## Language`

### Async Tasks + Runtime API (Phase 20)

- DurableTaskManager(SQLite) / CLI: /task, /task list, /task add, /task cancel, /task log
- Runtime API: `serve --http --port 8080`，仅 127.0.0.1，需 API Key
- 端点：POST /v1/threads / POST /v1/threads/{id}/turns / GET /v1/threads/{id}/events
- 建 thread 可带 `{"workspace": "/绝对路径"}`：存在 `runtime_threads.workspace`（老库打开时自动补列），每一轮用 `ServeMode.createHeadlessAgent(client, workspace)` 建 Agent（`ToolRegistry.setProjectPath`，同微信通道）；不带时是启动目录。响应带回实际生效的 `workspace`。每轮仍是新 Agent，不带上一轮上下文

### Image Input (Phase 21)

- ContentPart 支持图片 block（base64 + mimeType）
- ImageProcessor：铺白底/缩放 2000x2000/压缩 5MB
- 输入：`@image:file:///path.png` / `@image:/path.png` / `@image:relative.png`
- GLM-5V-Turbo 通过 `/model glm-5v-turbo` 切换
- Provider 通过 `supportsImageInput()` 声明是否接收图片；不支持时保留文字上下文并省略图片 payload
- 历史 image payload 替换为文本占位，避免旧截图消耗上下文

---

## Core File Descriptions

### Main.java
入口分流：wechat / serve --http / 交互式 CLI

### InteractiveSession.java
交互式会话：组装终端、渲染器、工具层、MCP、Skill、Agent / 主循环 / 斜杠命令分发 / 普通输入交给 Agent。Banner 在 `StartupScreen`，`.env` 与日志在 `CliBootstrap`，原始按键与 raw mode 在 `TerminalInput` / `CancelSupport`

### Agent.java
ReAct 主循环 / 对话历史 / 工具调用与结果回灌

### ConversationLedger.java
system / user / assistant / tool_call / tool_result 原始消息的 append-only JSONL 账本 / mode-actor-source 归因 / POSIX 权限收紧

### PlanModeRunner.java
/plan 计划模式：同一个 Agent 先用 `RunScope(PLANNING_TOOLS, OUT_OF_SCOPE_REASON)` 只读规划（工具列表照发，白名单外的调用拒绝），审阅（执行 / 取消 / 补充后重新规划）后再不限工具执行 / 计划文本取 `Agent.lastFinalContent()` / 规划说明 `prompts/modes/plan.md`（2026-10-13 起替代 PlanExecuteAgent + Planner + ExecutionPlan）/ 规划回复以 `【待确认】` 结尾时不进审阅，`pendingClarification()` 交给入口保存，下一条输入走 `resume()` 接着只读规划（2026-10-15 起）

### ReadOnlyExplorer.java
`spawn_agent` 的实现 / 只读工具白名单 / 硬轮数上限 / ModelContext 作用域绑定

### SubAgent.java
可配置角色子代理 / 独立对话历史 / Worker 用工具、Planner/Reviewer 不用

### ToolRegistry.java
11 个核心内置工具 + MCP 动态工具 / executeTools() 并行入口 / ToolInvocation / ToolExecutionResult。代码理解默认路径是 `glob_files` / `grep_code` / `read_file` 现用现查，`grep_code` 优先走 ripgrep 并按 `max_results` / `head_limit` / `max_chars` 渐进返回，`search_code` 保留为 RAG 语义辅助。确定性搜索链路的回归样例见 `docs/code-search-golden-set.md`。

### MCP Package
McpServerManager / McpClient / JsonRpcClient / StdioTransport / StreamableHttpTransport / McpSchemaSanitizer / resources/ / mention/ / notifications/

### TUI Package
TuiBootstrap / LanternaWindow / TuiSessionController / pane/ / hitl/ / history/ / highlight/

### LLM Clients
- GLMClient：glm-5.3，glm-5v 开头切多模态接口，其余走 Coding Plan 端点；可通过 GLM_BASE_URL 覆盖（Coding Plan 到期但持有推理资源包时指向 https://open.bigmodel.cn/api/paas/v4）。上下文窗口按模型名分支：glm-5.2 / glm-5.3 报 1M，glm-5.3-flash 与其余型号报 200K
- DeepSeekClient：deepseek-v4-flash，thinking + tool calls 带回 reasoning_content
- StepClient：step-3.5-flash，可通过 STEP_BASE_URL 切通道
- KimiClient：kimi-k2.6，thinking + tool calls 带回 reasoning_content
- FreeLlmApiClient：auto，默认 http://localhost:5173/v1，OpenAI-compatible 本地网关；可用 `/config provider freellmapi ...` 写入配置后 `/model freellmapi` 切换
- XfyunMaaSClient：Qwen3.6-35B-A3B，默认 https://maas-api.cn-huabei-1.xf-yun.com/v2，OpenAI-compatible 讯飞星辰 MaaS；可用 `/config provider xfyun ...` 写入配置后 `/model xfyun` 切换。`model` 必须使用 MaaS 服务管控页展示的 modelId；微调模型可配置 `--lora-id <resourceId>`，作为 HTTP header `lora_id` 发出；该 provider 不发送 yagent 内置 tools。
- AgnesClient：agnes-2.0-flash，默认 https://apihub.agnes-ai.com/v1，OpenAI-compatible Agnes AI，默认 1M context window；可用 `/config provider agnes ...` 写入配置后 `/model agnes` 切换，支持流式输出和 tools。

---

## .env.example Reference

```bash
GLM_API_KEY=your_api_key_here
# GLM_MODEL=glm-5.3
# GLM_MODEL=glm-5v-turbo
# GLM_BASE_URL=https://open.bigmodel.cn/api/paas/v4
# DEEPSEEK_API_KEY=your_deepseek_api_key_here
# DEEPSEEK_MODEL=deepseek-v4-flash
# STEP_API_KEY=your_step_api_key_here
# STEP_MODEL=step-3.5-flash
# STEP_BASE_URL=https://api.stepfun.com/v1
# KIMI_API_KEY=your_kimi_api_key_here
# MOONSHOT_API_KEY=your_moonshot_api_key_here
# KIMI_MODEL=kimi-k2.6
# KIMI_BASE_URL=https://api.moonshot.ai/v1
# FREELLMAPI_API_KEY=your_freellmapi_unified_key_here
# FREELLMAPI_MODEL=auto
# FREELLMAPI_BASE_URL=http://localhost:5173/v1
# AGNES_API_KEY=your_agnes_api_key_here
# AGNES_MODEL=agnes-2.0-flash
# AGNES_BASE_URL=https://apihub.agnes-ai.com/v1
# XFYUN_MAAS_API_KEY=your_xfyun_maas_api_key_here
# XFYUN_MAAS_MODEL=Qwen3.6-35B-A3B
# XFYUN_MAAS_BASE_URL=https://maas-api.cn-huabei-1.xf-yun.com/v2
# XFYUN_MAAS_LORA_ID=0
EMBEDDING_PROVIDER=ollama
EMBEDDING_MODEL=nomic-embed-text:latest
EMBEDDING_BASE_URL=http://localhost:11434
# EMBEDDING_API_KEY=your_api_key_here
# PAICLI_LOG_LEVEL=INFO
# PAICLI_LOG_DIR=/Users/yourname/.paicli/logs
# PAICLI_LOG_MAX_HISTORY=7
# PAICLI_LOG_MAX_FILE_SIZE=10MB
# PAICLI_LOG_TOTAL_SIZE_CAP=100MB
# PAICLI_SNAPSHOT_ENABLED=true
# PAICLI_SNAPSHOT_MAX=50
# PAICLI_SNAPSHOT_EXCLUDES=.git,.paicli/snapshots,target,node_modules,dist,.idea,*.class,*.jar
# PAICLI_SNAPSHOT_DIR=/Users/yourname/.paicli/snapshots
# PAICLI_TUI=true
# NO_TUI=true
```

---

## Test Coverage Summary

测试覆盖偏向：解析、计划结构、HITL 策略、策略层拦截、MCP 协议、资源输入层、长上下文策略与 Skill 加载。

不覆盖：真实 LLM 联调、真实 Embedding API、真实 MCP server 联调、终端完整手工体验。

完整测试类列表：CliCommandParserTest / MainBrowserCommandTest / PlanReviewInputParserTest / PlanModeRunnerTest / MainInputNormalizationTest / MemoryEntryTest / LongTermMemoryTest / MemoryIndexBuilderTest / MemoryManagerTest / ExplicitMemoryHintsTest / ContextProfileTest / AgentMemoryHintTest / AgentWebSearchDecisionTest / AgentRoleTest / AgentMessageTest / ReadOnlyExplorerTest / EmbeddingClientTest / SearchResultTest / NetworkPolicyTest / HtmlExtractorTest / WebFetcherTest / SearchProviderFactoryTest / ZhipuSearchProviderTest / VectorStoreTest / CodeChunkerTest / CodeAnalyzerTest / CodeIndexTest / ApprovalPolicyTest / ApprovalResultTest / HitlToolRegistryTest / TerminalHitlHandlerTest / ToolRegistryTest / TurnToolPolicyTest / BrowserSessionTest / BrowserConnectivityCheckTest / SensitivePagePolicyTest / BrowserGuardTest / McpSchemaSanitizerTest / McpConfigLoaderTest / JsonRpcClientTest / McpToolBridgeTest / McpResourceCacheTest / AtMentionParserTest / AtMentionExpanderTest / AtMentionCompleterTest / NotificationRouterTest / PathGuardTest / CommandGuardTest / AuditLogTest / SkillFrontmatterParserTest / SkillRegistryTest / SkillStateStoreTest / SkillBuiltinExtractorTest / SkillContextBufferTest / SkillIndexFormatterTest / LoadSkillToolTest / SkillCommandHandlerTest / BetterHarnessOptionsTest / BetterHarnessEvidenceCollectorTest / BetterHarnessRunnerTest

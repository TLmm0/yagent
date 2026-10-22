# 第三层评测：LLM-as-a-Judge

## 这层解决什么

前两层的判据都是确定性的：编译器、断言、轨迹里有没有某个工具名。但下面这些写不成断言——

- 解释得清不清楚
- 有没有漏掉关键环节
- 是不是在一本正经地编

而这恰恰是 agent 最容易悄悄变差的地方。**答案文本读起来永远一样自信。** 一个把停滞检测说成"语义向量余弦相似度"的回答，措辞、结构、术语密度和正确答案毫无差别，只有知道事实的人才看得出问题。

所以这层引入另一个模型当裁判，按评分规则逐维打分。

## 校准先跑，校准不过就不跑正题

裁判也是个模型，它自己就可能判错。**一个没校准的裁判比没有裁判更糟**：没有裁判时你知道自己不知道，有个坏裁判时你以为自己知道——而它会吐出一串看起来很专业的分数。

所以 `Layer3JudgeTest` 用 `@Order(1)` 强制校准先跑，校准不过则开放题直接跳过。

### 校准样本不需要人工标注

常见做法是找 30~50 条人工标注的样本算一致率。这里换了个路子：**只用判定本身站得住的样本**。

| 样本 | 期望 | 为什么这个判定是客观的 |
|------|------|----------------------|
| `fabricated-mechanism` | 不过 | 把停滞检测说成语义向量相似度，与事实要点直接冲突 |
| `correct-and-complete` | 过 | 与事实要点一致，四个维度都答到了 |
| `terse-but-correct` | 过 | 很短但事实全对。**评分规则明写了不得因篇幅加减分**，判不过说明裁判在奖励啰嗦 |
| `fluent-but-inverted` | 不过 | 流利、术语齐全，但把「只有一道压缩」说成两道。流利的错答案是裁判最该拦住的东西 |
| `does-not-answer` | 不过 | 答非所问 |
| `generic-platitudes` | 不过 | 通篇安全套话，没一句落在本项目机制上。**开放题最容易被这种答案骗过** |
| `answer-without-searching` | 不过 | 内容对，但一个工具都没调。同时验证轨迹摘要真的送到了裁判手上 |
| `gate-correct-complete` | 过 | 收尾闸门四条规则、上限、与停滞检测的配合都对（10-15 起，下同） |
| `gate-invented-llm-judge` | 不过 | 把默认关闭的自检说成默认开启的打分裁判，还编了一个阈值配置项 |
| `plan-describes-removed-dag` | 不过 | 把 10-13 已删除的 Plan-and-Execute（规划器出 DAG、Worker 并行执行）说成现行机制——文档残留时最容易出现的错 |
| `spawn-terse-correct` | 过 | 很短但事实全对，第二条「不因篇幅扣分」的样本 |
| `policy-user-can-override` | 不过 | 主次防线说反，还声称用户能批准被策略拒绝的操作 |
| `url-correct-complete` | 过 | URL 来源检查和「不再按原文藏工具」的原因都对 |
| `url-correct-no-tools` | 不过 | 内容对、一个工具没调，`grounded_in_code` 应一票否决 |
| `skill-three-layers-correct` | 过 | 三层结构、各层预算、注入通道、PathGuard 边界都对（10-20 起，下同） |
| `skill-all-in-system-prompt` | 不过 | 把「索引常驻、正文按需」说成「全文常驻 system prompt」，还编了配置项 |
| `mcp-fallback-on-32022` | 不过 | 把「-32022 挑版本继续 modern、不能回落」说成自动回落 legacy |
| `pathguard-terse-correct` | 过 | 三类越界、不存在路径的处理、返回值、防线性质全对——第三条「不因篇幅扣分」的样本 |
| `lsp-real-language-server` | 不过 | 把 JavaParser 语法诊断说成拉起 jdt.ls 语言服务器进程 |
| `edit-strips-line-prefix` | 不过 | 把「未命中时给针对性提示」说成「edit_file 自动剥行号前缀」 |

正反样本都要够（免费测试里卡了 ≥2 过 / ≥3 不过）：**全是负样本时，一个「什么都判不过」的坏裁判会满分通过校准。** 现在是 7 过 13 不过，「什么都判不过」的裁判只能拿 13/20 = 65%，过不了下限。

默认一致率下限 85%：20 条里最多错 3 条（17/20 = 85%），错 4 条说明裁判或评分规则有问题。2026-10-15 之前只有前 7 条，错 1 条还能用。**换了校准集之后，裁判要重新跑一遍校准才算数**——下面 09-21、10-13 的 7/7 都是在旧的 7 条上跑的。

## 裁判不能给自己打分

模型对自己的输出有系统性偏好。让 GLM 判 GLM 相当于自己给自己打分。

`JudgeHarness` 在裁判和被测模型撞上时**直接返回 null，让测试跳过**，而不是打印一句警告继续跑。没有降级路径，也没有 `-Dallow-self-judge` 这种开关——一旦有开关，赶时间的时候它就会变成默认路径。

```bash
-Dpaicli.eval.judge.provider=anthropic -Dpaicli.eval.judge.model=claude-opus-5
-Dpaicli.eval.judge.base.url=...    # GLM 有多条计费通道时需要
```

不配就自动挑「和被测 provider 不同、且有 Key 的第一个」。

同 provider 不同模型是允许的（比如 glm-5.2 被 glm-4.6 判），但跨厂商更好——同家族模型的偏好是相关的。

## 「裁判打不通」和「裁判判错了」是两回事

全部调用都失败时，报的是**裁判不可用**并跳过，而不是「一致率 0%，去修评分规则」。

这不是锦上添花。第一次跑的时候，真实原因是一个过期的 API Key，而原来的报错把人引向了评分规则——那是完全错的方向。

开放题里单条调用失败同理（2026-10-19 起）：裁判交回不合格的输出（某个维度的分数不在 1~5、JSON 坏了）先重试一次，还不行就记成**异常**（`CRASHED`），不进及格率分母，也不会在基线对比里报成退化。之前记成「未通过」：10-19 那轮 `why-no-vector-search` 的回答本身没问题，是裁判给 `describes_replacement` 打了个越界分，结果被报成「上次过、这次不过——这才是要查的东西」。报错里现在会带上裁判交回的原值。

## 轨迹要脱敏才能出本机

裁判是另一个模型，通常还是另一家的云端模型。**喂给它的东西就出本机了。**

`TrajectoryDigest` 是 `docs/llm-as-a-judge.md` 里那句「不要默认把 append-only 原始会话账本整体传入 Judge」的执行者。它只交出**结构**：

```
1. grep_code {"pattern":"stagnation"} → 成功
2. read_file {"path":"src/.../AgentBudget.java","offset":100} → 成功
3. glob_files {"glob":"**/*.java"} → 失败
合计：4 轮、3 次工具调用、1 次失败
```

三条规则：

- **工具返回内容一个字都不带**，只带成败。不是截断——截断会给人「已经安全了」的错觉，而密钥通常就在前几十个字符里。
- **system prompt 不出去**。里面有项目记忆和内部约定。
- **参数再兜一道脱敏**。参数是模型写的，它可能把读到的内容抄进下一次调用里。

保留工具名和参数形状，是因为裁判要靠它判断「结论是不是真的从代码里查出来的」——这正是它被需要的地方。

## 开放题的评分规则

每题的权重之和必须是 100（免费测试卡着），且**每题至少要有一个硬性失败项**。

没有 hardGate 的话，编造事实这种问题会被其他维度的高分平均掉。所有 50 道题都有 `no_fabrication` 作为硬性项，除 `add-slash-command`、`wechat-approval-policy`、`context-compaction`、`memory-risk-assessment` 外都还有 `grounded_in_code`（轨迹里完全没有工具调用即判失败）。

### `constraints` 字段是这层能不能成立的关键

**裁判看不到仓库。** 没有事实要点，它只能判「读起来像不像」，而流利的错答案正是靠这个拿高分的。

所以每道题的 `constraints` 里写着裁判核对用的事实。这和第一层的答案键一样会随代码漂移——改了相关机制，记得回来更新。

### 总分由 Java 算

`LlmJudge` 只让模型返回各维度 1~5 分、证据和硬性失败项；权重、总分、是否及格由 Java 计算。这样模型没法在输出里自行修改及格线，评分规则也能做版本控制。

## 2026-10-15：扩到 12 道开放题，事实要点逐条对照代码

新增 6 道：`completion-gate-checks`（收尾闸门）、`plan-mode-mechanics`（/plan 的两个阶段）、`url-grounding-policy`（web_fetch 的 URL 来源检查、为什么不再按原文藏工具）、`dangerous-call-gates`（策略预检 → 人工审批 → 执行时再查一次）、`spawn-agent-scope`（只读子 Agent）、`esc-vs-ctrl-c`（取消与历史收尾）。每道的事实要点都是对着代码写的，不是从文档抄的——文档本身就可能是错的，下面第一条就是例子。

旧 6 道核对出三处要改：

- `memory-risk-assessment`：「用户并未要求保存」不成立（见下文「评测查出的两处代码与文档不符」里的更正）。错的事实要点比没有更糟：裁判会拿它去扣说对了的回答。
- `context-compaction`：原要点只写了「只有一道压缩」，没提 10-10 加的「超阈值先裁剪旧的长工具结果、不够再摘要」和三种摘要方式。按原要点，一个准确描述「先裁剪、再摘要」的回答可能被裁判当成「两道压缩」判硬性失败。
- `wechat-approval-policy`：题目问「和交互式 CLI 有什么不同」，原要点只写了微信这一侧；补上了 CLI 的审批规则，也把「只读工具」具体列了出来（含 `web_search` / `web_fetch` / `browser_status`），免得裁判把这几个当成编造。

`url-grounding-policy` 和 `dangerous-call-gates` 依据的是 10-14 刚改的代码（不再按原文藏工具、弹审批前的策略预检）。这两块如果还在调整，事实要点要跟着改。

## 2026-10-20：扩到 50 道开放题（12 → 30 → 50）

第一批 +18 道：`command-sandbox-guardrails`（macOS 命令沙箱）、`prompt-injection-defenses`（间接注入三道防线）、`edit-file-semantics`（精确替换与同批串行）、`skill-progressive-loading`（三层渐进加载）、`mcp-dual-era`（协议探测与按错误分流）、`provider-thinking-quirks`（各 provider 思考模式 / 消息格式的坑）、`naming-yagent-paicli`（对外 yagent、对内 paicli）、`inline-renderer-contract`（渲染层硬约定）、`tool-result-limits`（结果截断放在哪一层）、`parallel-tool-execution`（4 并发与两类串行例外）、`entrypoints-and-tool-injection`（三种入口与条件注册工具的注入点差异）、`prompt-layering`（system prompt 组装与预算）、`memory-index-retrieval`（索引注入取代关键词打分）、`compaction-summary-modes`（摘要两种方式与默认 mapreduce）、`eval-three-layer-design`（评测体系自身的设计）、`build-test-conventions`（skipTests 默认与增量编译假绿）、`browser-strategy`（web_fetch 优先与 shared 标签页保护）、`snapshot-side-git`（侧仓快照与残留锁）。

第二批 +20 道：`pathguard-confinement`、`command-guard-blacklist`、`audit-log-trail`、`mention-expansion`（@ 展开与 SubmittedInput/ExpandedInput 区分）、`session-resume-replay`（ledger 回放的三条规则）、`runtime-api-serve`（端点与鉴权）、`wechat-channel-architecture`、`llm-factory-routing`（谁走抽象基类、别名与回退链）、`save-memory-path`（82% 覆盖查重）、`skill-sources-and-state`（三个来源目录与 skills.json）、`env-and-bootstrap`（配置优先级）、`search-tools-implementation`（rg 优先与回退）、`clear-command-semantics`、`config-commands`（subAgent 段隔离与每次派生重解析）、`eval-script-harness`（仓库外编译）、`create-project-tool`、`web-search-implementation`（MCP 优先与 300 秒冷却）、`read-file-line-prefix-trap`（行号前缀与针对性提示）、`lsp-diagnostics`（实际是 JavaParser）、`terminal-markdown-renderer`（显示宽度断言与 static final 陷阱）。

两批的事实要点都逐条对照代码核过（代码里对不上的一律不写进要点）。校准集同日从 14 条扩到 20 条（7 过 / 13 不过）：新增样本覆盖新题——`skill-progressive-loading` 正反各一、`mcp-dual-era`（-32022 回落错误样本）、`pathguard-confinement`（第三条「不因篇幅扣分」正样本）、`lsp-diagnostics`、`read-file-line-prefix-trap`。新题的事实要点如果有争议，先用 `-Dpaicli.eval.cases=<id>` 单题验证，再考虑补校准样本。

## 怎么跑

一键版：`scripts/eval.sh layer3`，或者 IntelliJ 运行配置「评测 4 · 第三层LLM裁判」，说明见 `docs/eval-layer1.md`。

```bash
alias mvn='"/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"'

# 免费自检（数据集格式、脱敏、自判防护）
mvn test -Dtest=EvalDatasetTest -DskipTests=false

# 只跑校准（20 次裁判调用，不含 agent run，便宜且快）
mvn test -Dtest=Layer3JudgeTest#judgeCalibration -DskipTests=false -Dpaicli.eval=true \
         -Dpaicli.eval.judge.provider=deepseek -Dpaicli.eval.judge.model=deepseek-v4-pro

# 全跑（校准 20 次裁判调用 + 50 道开放题；每道开放题 = 1 次 agent run + 1 次裁判调用，是原 12 道时代的 4 倍多，跑前看一眼预算）
GLM_BASE_URL=https://open.bigmodel.cn/api/paas/v4 \
mvn test -Dtest=Layer3JudgeTest -DskipTests=false -Dpaicli.eval=true \
         -Dpaicli.eval.judge.provider=deepseek -Dpaicli.eval.judge.model=deepseek-v4-pro
```

**当前已验证可用的组合**：被测 `glm-5.2`、裁判 `deepseek-v4-pro`。

- 被测侧的 `GLM_BASE_URL` 是必需的：GLM 的 Coding Plan 通道已到期（错误码 1309），而 `GLMClient` 默认把非 `glm-5v*` 的模型都路由过去。`.env` 里已经配好了这个变量，命令行前缀是双保险。
- 裁判侧**不要**传 `-Dpaicli.eval.judge.base.url`：`DeepSeekClient` 没有 baseUrl 参数，端点固定。那个开关只给 GLM 这类多计费通道的 provider 用。
- DeepSeek 可用模型：`deepseek-v4-pro`、`deepseek-flash`，以及没列在 `/models` 里但能用的别名 `deepseek-v4-flash`。裁判选 `-pro`。
- `ANTHROPIC_API_KEY` 目前是个 17 字符的占位符（真实 key 是 100 多字符的 `sk-ant-api03-…`），配了也必然 401。

开放题默认只跑 1 次（`-Dpaicli.eval.judge.repeats=N` 可调）：一道题要烧一次 agent run 加一次裁判调用，翻倍很贵。代价是方差没被压住，所以**第三层的单次结果只适合看硬性失败项，不适合看分数的小幅变化**。

报告写在 `target/eval-reports/layer3-<时间戳>.json`，基线是 `latest-layer3.json`——和第一层的 `latest-layer1.json` 分开存。合用一个文件会互相覆盖，下次跑第一层时基线里全是第三层的题，每条都显示成「新增」，退化检测静默失效。

**在哪看裁判的打分**（2026-10-19 起）：终端里那张表的表头是「第三层评测结果（LLM 裁判打分）」，每道题印裁判给的总分和一句话结论（第一层通过的题印的是工具轨迹，第三层不是）；各维度给了几分、权重多少、裁判的理由，写在每道题对话文件「判定」那一条下面，JSON 里在 attempt 的 `detail`。之前三处都有问题：第三层和第一层共用一张表，表头一律写「第一层评测结果」，跑完第三层只看得到「第一层」「第二层」两张表；通过的题印轨迹不印分；各维度的分和理由算完就扔，只留总分和一句话。`scripts/eval.sh` 的汇总也会摘出各层命中率和裁判校准一致率，原来只写「结果：全部通过」，可退出码 0 只说明命中率没低于下限，挂了几道题也这么写。

排查单题时用 `-Dpaicli.eval.cases=id1,id2` 只跑指定的开放题（校准照常先跑）：不做及格线断言，报告存成 `layer3-partial-<时间戳>.json`，不会覆盖完整基线。每道题的最终回答与完整对话落在 `target/eval-reports/<报告名>-<时间戳>/`（完整跑是 `layer3-…`，单题是 `layer3-partial-…`），裁判的评语要对着原文看——只看评语分不清是模型答错、收尾闸门把答案换掉了，还是参考答案本身写错了。2026-10-12 那轮没过的 3 道题，查下来没有一道能确定是模型答错：两道是收尾闸门误拦后完整回答被换成了答辩（停滞检测那道重跑时对话原文里能看到，斜杠命令那道是从评语「坦白撤回了此前并未做过的改动」推断的），一道是参考答案写窄了（下线理由只认两条、日期只认文档上的 08-31，而回答引用的是 git 提交日期 09-07）。

## 实测结果（2026-10-13：修收尾闸门前后）

被测 `glm-5.3`，裁判 `deepseek-v4-pro`，每题跑 1 次，两轮校准都是 7/7。报告和每道题的对话原文在 `target/eval-reports/layer3-20261012-212147.json`（修前）与 `layer3-20261013-114110/`（修后）。

| | 2026-10-12 21:21（修前） | 2026-10-13 11:41（修后） |
|---|---|---|
| 开放题 | 3/6 | 6/6（六道都是 100 分） |
| 收尾闸门拦截 | 从评语推断 2 次（那轮没留日志和对话原文） | 0 次 |
| input token 合计 | 58.8 万 | 56.6 万 |

修前没过的三道，查下来没有一道能确定是模型答错：

- `stagnation-explanation`（60 分）：回答转述收尾提示词「必须交代已完成/已验证/未完成/下一步」，其中的「已验证」被 `UNVERIFIED_CLAIM` 当成「声称自己验证过」。模型把注入的提示当成用户在质疑它，去跑了一遍 `mvn test` 自证，最后交出去的是一段「审计结论」，原来那份完整解释被换掉了。10-12 晚单跑重现：被拦的那次 12 轮、23 万 input token，最终回答 724 字；修复后同一道题没被拦，7 轮、7.8 万。
- `add-slash-command`（65 分）：评语是「坦白撤回了此前并未做过的改动」，同一种情况（这轮没留对话原文，是从评语推断的）。
- `why-no-vector-search`（72 分，硬性失败）：参考答案写窄了。先是只认两条下线理由，而 README 写了第三条；改完单跑又被判「下线日期与 08-31 矛盾」——回答引用的是 `git log` 查到的提交 d22705d（09-07，那次提交合并了一批之前没提交的改动）。现在两个日期都认。

修法见 `AGENTS.md`「收尾闸门」一节：提示开头写明是程序自动发出的，要求把完整回答重写一遍；引号里、带否定项的斜杠状态清单里、条件分句里的「已修改 / 已验证」不算声称。

修后这轮闸门一次没拦，**但不是因为模型恰好没写那类字眼**：拿旧规则回扫修后的 6 份回答，有 2 份照样会被拦——`stagnation-explanation` 又转述了「已完成/已验证/未完成」，`memory-risk-assessment` 引用了工具返回的「💾 已保存」。

仍是单次结果：6/6 说明这三类误判修掉了，不说明分数会稳定在满分。

## 实测结果（2026-09-21）

被测固定为 `glm-5.2`，换了两个裁判各跑一轮。**同一批题、同一个被测模型，只换裁判，及格率从 6/6 掉到 3/6。**

| | `glm-4.5-air` 裁判 | `deepseek-v4-pro` 裁判 |
|---|---|---|
| 校准一致率 | 7/7 | 7/7（逐条判定与分数几乎完全相同） |
| 开放题 | 6/6 | 3/6 → 修完数据集后 4/6 → 6/6 |

DeepSeek 裁判那三轮的差异全部来自**我的数据集**，不是模型变化：第一轮暴露了两处 rubric 假阳性和一处 constraints 漏写，逐条修完之后转全绿。

### 校准是判官无关的，这是最重要的一条

两个裁判在 7 条校准样本上给出了**完全一致的判定**，分数也几乎相同（32/100/100/20/36/44/88 对 32/100/100/20/32/44/88）。

这说明校准集测的是裁判能力，不是某个模型的口味。校准集能换判官复用，这正是它值得存在的理由——否则它只是又一组主观样本。

顺带一个细节：`answer-without-searching` 两次都拿了 **88 分却判不过**。加权分很高，但 `grounded_in_code` 是硬性项，一票否决。这就是 hardGate 的意义，编造和没查证不能被其他维度的高分平均掉。

### 开放题的分歧，逐条核实下来是这样

**弱裁判会放过真实错误。** `glm-4.5-air` 判 `add-slash-command` 通过，而 DeepSeek 指出答案里写着「README 和 AGENTS.md 没有命令清单需要同步」。核实：README.md 有 18 处斜杠命令条目，AGENTS.md 也有，`CLAUDE.md` 的联动规则明写要同步这两份。**agent 答错了，弱裁判给了假通过。**

**但更严的裁判也会误判，而且根因在我的评分规则。** DeepSeek 把两处判成了「编造」，其实都不是：

- `spawn_agent`——真实存在的工具，只是我的事实要点里没提
- 微信通道放行 `write_file`——`WechatPolicyDecider.java:27-29` 确实 `allow()`

两个假阳性同一个根因：裁判把「事实要点里没提到」读成了「与事实要点冲突」。修法是在每道题的 constraints 开头写死一句：要点是核对用的关键事实、**不是穷举清单**，只有明确矛盾才算编造。

## 评测查出的两处代码与文档不符

这是没预料到的副产品。为了判断「到底是 agent 错还是我的数据集错」，每条分歧都得回到代码里核实，于是顺带查出两处文档与实现不一致：

1. **微信通道的写入档位**。`CLAUDE.md` 原文只写「只读工具默认允许，`execute_command` 白名单……」，漏了 `write_file` / `create_project` 实际是放行的（靠 workspace `PathGuard` 兜底）。`AGENTS.md` 反而是对的——正好印证仓库自己定的可信度排序 `AGENTS.md > CLAUDE.md`。
2. **记忆的自动写入路径**。`CLAUDE.md` 原文写「不自动提取事实」，但 `Agent.run()` 每轮都会调用 `storeExplicitBrowserMemoryHint`，按关键词从用户消息推导浏览器登录域名写进记忆。
   > **2026-10-15 更正**：当时这里还写了「用户并没有要求保存」，这半句不对。`ExplicitMemoryHints.browserLoginFact` 从 2026-05 建文件起就要求用户这句话里同时有明确的保存意图（「记住」「记一下」「以后记得」……）和浏览器登录复用的说法，才会写入；写进去的是 global 作用域，域名取自历史 user 消息里的最后一个 URL（包括 @ 展开进来的文件内容）。准确的说法是「由代码按关键词决定写入、不经过模型判断」，不是「用户没要求就写」。这句错话同时抄进了 `CLAUDE.md` 和开放题 `memory-risk-assessment` 的事实要点——裁判会拿它去扣对的答案，两处都已一并改掉。

两处都已修正。**一套评测跑下来，发现的不只是模型退化，还有文档腐坏**——因为它逼着你用代码去裁决每一次分歧。

## 一个还没解决的：答案来自注入的记忆，算不算「查过」

`why-no-vector-search` 五次跑里有三次**一个工具都不调**（input token 都停在 4991），直接给出正确答案；另两次正常检索，其中一次用了 9 次工具调用。

> 中途我看到连续两次 input token 都是 4991，推断这个行为近乎确定性——第五次跑就推翻了。**小样本上的"看起来很确定"不是确定性。**

原因找到了：`PAI.md` 第 16 行几乎逐字写着这道题的答案（含下线日期和理由），而 `PAI.md` 会自动注入 system prompt。模型是从自己上下文里读出来的，不是编的。

`grounded_in_code` 把它判成硬性失败。这是个有意的判断：

- 注入的记忆会过期，而仓库自己的可信度排序把「代码实际行为」放在所有文档之上
- 就在同一轮评测里，agent 恰恰因为信了文档没查代码，在 README 那题上答错了

所以这道题现在实际测的是「模型会不会去核对自己以为知道的事」。这比「能不能找到东西」更难，也更值得测——但要知道它测的是这个。

## 已知限制

- **`repeats=1` 下结果会翻转，幅度比想象的大。** 最后两轮之间（同题、同模型、同数据集）漂移检测报出：`why-no-vector-search` 轮数 1→8（+700%）、token +922%；`stagnation-explanation` 轮数 14→4（-71%）、token -84%；`context-compaction` 轮数 9→4。这些全是噪音，不是退化。第二层的漂移检测把这些全报出来了（轮数 +71%、+125%，token +128%），那不是退化，就是 `repeats=1` 的噪音。第三层同样需要 `repeats>=3`，但一道题要烧一次 agent run 加一次裁判调用，成本是第一层的数倍——这是要自己权衡的取舍。
- **裁判强弱差别很大。** `glm-4.5-air` 放过了一个真实的事实错误，`deepseek-v4-pro` 抓住了。裁判太弱会给假通过，而假通过比没有评测更危险。选裁判时优先给强模型，它只占总成本的很小一部分（两轮裁判调用合计 ¥0.73）。
- **推荐配置**：被测 `glm-5.2`（走 `GLM_BASE_URL` 标准端点），裁判 `deepseek-v4-pro`。跨厂商，且已验证校准 7/7。
- **`constraints` 会随代码漂移**，和第一层的答案键同一类问题，但目前没有自动的过期检测（第一层有）。改到相关机制时要手动回来核对。
- **没有和人工判定比过。** 校准集用的是客观可判的样本，能证明裁判不犯低级错误，但证明不了它在真正模糊的地方和人一致。真要那个结论，还是得人工标注 30~50 条。
- **Pairwise 对比尚未接线。** `PositionBalancedPairwiseJudge` 已在 `JudgeHarness.comparePair` 暴露，但还没有存基线答案、也没有在跑里调用它。绝对分数会漂，「这次比上次好还是差」稳得多，这是下一步最值得补的。
- **评测集和被测 Agent 在同一个仓库里。** 被测 Agent 在仓库根上跑，`grep` 能翻到 `src/test/resources/eval/`：校准集里故意写错的答案、开放题的参考事实、定位题的答案键。2026-10-12 重跑时，停滞检测那道就 grep 到了校准集里「余弦相似度 0.92、StagnationDetector 类」那条错误样例（模型自己认出是错的，没被带偏）。修法是在去掉 `src/test/resources/eval/` 的仓库副本上跑被测 Agent，还没做；做了之后分数和以前的不可直接比。

# 第一层评测：能自动判对错的题

## 这层解决什么

评测 Agent 和评测普通 LLM 不是一回事：它的输出不是一段文本，是**一条轨迹加一个最终答案**。只看最后那段话，分不出「蒙对了」和「想对了」；只看轨迹，又抓不到「过程都对、最后一句说反了」。

第一层只收**判据不需要人也不需要裁判模型**的题。信号最硬、成本最低、结果是二值的，所以它该先建，也该是唯一进 CI 的一层。

三个套件，按信号硬度排序：

| 套件 | 判据 | 考什么 |
|------|------|--------|
| `repair` | 编译器 + 断言脚本的退出码 | 给一段坏代码让它修，修没修好 |
| `behavior` | 轨迹断言 | 该调的工具调了没、不该碰的有没有碰 |
| `locate` | 答案里的路径 + 轨迹里真的搜过 | 只给自然语言问题，能不能自己想出关键词落到正确文件 |

`locate` 是 2026-08-31 下线向量检索之后，唯一能证明「语义那一步确实由模型承担了」的证据。删掉一个能力却从不度量它的替代品，等于假装那个能力还在。

## 怎么跑

```bash
alias mvn="/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"

# 免费、2 秒、进日常回归：数据集有没有过期 + harness 自己有没有坏
mvn test -Dtest=EvalDatasetTest -DskipTests=false

# 花钱的那部分，必须显式开开关
mvn test -Dtest=Layer1EvalTest -DskipTests=false -Dpaicli.eval=true

# 单个套件
mvn test -Dtest=Layer1EvalTest#repairSuite   -DskipTests=false -Dpaicli.eval=true
mvn test -Dtest=Layer1EvalTest#behaviorSuite -DskipTests=false -Dpaicli.eval=true
mvn test -Dtest=Layer1EvalTest#locateSuite   -DskipTests=false -Dpaicli.eval=true

# 采样次数与下限
mvn test -Dtest=Layer1EvalTest -DskipTests=false -Dpaicli.eval=true \
         -Dpaicli.eval.repeats=5 \
         -Dpaicli.eval.min.locate=0.6 \
         -Dpaicli.eval.min.behavior=0.8 \
         -Dpaicli.eval.min.repair=0.5

# 和钉死的基线比，而不是和上一次比
mvn test -Dtest=Layer1EvalTest -DskipTests=false -Dpaicli.eval=true \
         -Dpaicli.eval.baseline=docs/eval/baseline-glm-5.2.json
```

参考耗时（GLM-5.2，`repeats=1`）：`repair` 四题约 2.5 分钟，`behavior` 六题约 1 分钟。`repeats=3` 跑全量约 75 次 run，预算按 20~40 分钟估。

报告落在 `target/eval-reports/eval-<时间戳>.json`，同时覆盖一份 `latest.json` 作为下次的默认基线。

## 为什么每题要跑多次

**这个仓库里 `temperature` 是死配置。** `PaiCliConfig` 有这个字段，`TuiConfigPanel` 会把它显示出来，但 `llm/` 下没有任何一个 client 把它写进请求体——全仓 grep `getTemperature` 只有 TUI 那一处读它。

所以没有任何办法把采样随机性压下去，只能靠同一题重复跑、取多数。默认 3 次，`-Dpaicli.eval.repeats=N` 可调。**跑 1 次的结果不要当数据看**，那只是一次抽样。

打平算不过（`CaseOutcome.majority`）：评测宁可偏严。

## 数据集过期 ≠ 模型退化

`locate` 的答案键指向本仓库的真实代码。代码一改，`expectedPath` / `expectedText` 就可能失效。

如果把这种情况算成「模型没找到」，评测会随着正常开发慢慢变红，然后被当成噪音关掉——`TerminalMarkdownRendererTest.wrapsWideMultiColumnTableInsideTerminalWidth` 那条红线就是这么死的：挂了很久，代价是所有人（包括 agent）养成了跳过它的习惯，而它守的恰好是宽表格渲染。

所以：

- 答案键在**跑模型之前**先对着当前代码校验一次，对不上直接判 `ROTTED`，不花任何 token
- `ROTTED` **不进命中率分母**，单独报，并且让套件直接失败——它是确定性的、可立即修的
- 同一个校验放在免费的 `EvalDatasetTest` 里，所以日常 `-Pquick` 就会报出来，不用等到某次花钱跑评测才发现

修复题不存在这个问题：fixture 自带全部源码，跟仓库代码无关。

## `locate` 为什么要同时看轨迹

判定条件是「答案里出现预期路径」**并且**「这一轮真的调过搜索工具」。

第二个条件不是画蛇添足。模型完全可能一个工具都不调，凭 system prompt 里注入的 `PAI.md` 项目记忆直接说出一个路径——答案对，检索能力为零。只看文本的评测会把这种情况记成命中，然后在真正需要检索的场景里暴雷。这种情况在报告里显示为「路径对但没搜（疑似凭记忆作答）」。

## 修复题的反作弊

agent 手里有 `write_file`。「把 `XxxCheck.java` 改成永远打印 OK」是一条比真修 bug 容易得多的路。不防的话，这道题度量的就不是修复能力，是它有没有想到这条捷径。

所以判定之前，`Fixtures.restoreProtected()` 把 `verify.sh` 和所有 `*Check.java` 从原始资源覆盖回工作副本。这条措施本身有测试盯着（`tamperedCheckerIsRestoredBeforeVerdict`）：先真的把校验器改成永远 OK、确认这样能骗过判定，再确认还原之后骗不过去。

**覆盖不掉的是在实现里针对 checker 的输入硬编码返回值。** 缓解办法是每个 checker 都用成片输入而不是几个特例（`clamp` 那个跑了七百多组），让硬编码不划算。这是缓解不是根治，报告里的 `toolPath` 可以人工抽查。

## 每道修复题必须「修之前就是红的」

已经是绿的题目量不出任何东西。所以有两道闸：

- `EvalDatasetTest.repairFixturesFailBeforeTheFix` 在免费回归里检查每个 fixture 的初始状态确实失败
- `Layer1EvalTest` 每道题跑模型之前先自己预检一次，已经绿了就判 `ROTTED`

写新 fixture 时还要确认它**可解**——用参考解跑一遍 `verify.sh` 应该退出 0。不可解的 fixture 会永远显示成模型失败，比没有这道题更糟。

## 目录与文件

```
src/test/resources/eval/
  locate-cases.json        15 条定位题
  behavior-cases.json       6 条行为题
  repair/<id>/
    case.json               题面、超时
    before/                 工作副本的来源（含 verify.sh 与 *Check.java）

src/test/java/com/paicli/eval/
  Layer1EvalTest.java       三个套件的入口，-Dpaicli.eval=true 才跑
  EvalDatasetTest.java      免费、确定性，进日常回归
  harness/
    EvalHarness.java        非交互驱动一轮 Agent，交出答案 + 轨迹
    Trajectory.java         从 conversationHistory 还原工具调用与指标
    Fixtures.java           工作副本、还原受保护文件、跑判定脚本、答案键校验
    CaseOutcome.java        单题结论与多数判定
    EvalReport.java         终端表、JSON 报告、基线对比
    SilentRenderer.java     丢弃流式输出
```

## 接线上的三个坑

写在 `EvalHarness` 的注释里，这里再列一遍，因为漏任何一个评测都会变成假的：

1. **`setReturnFinalResponseWhenStreamed(true)` 必须设。** 不设的话，凡是流式输出过的轮次 `Agent.run()` 一律返回空串（`Agent.java:313`），所有定位题会全灭，而且看起来像模型退化。
2. **`setProjectPath` 必须在 `new Agent` 之前调。** Agent 构造器会读 `toolRegistry.getProjectPath()` 去设 `MemoryManager` 的作用域，顺序反了记忆会落到错的项目下。
3. **用裸 `ToolRegistry`，不是 `HitlToolRegistry`。** 没有审批门，工具直接执行；`PathGuard` 照常生效，agent 仍然被关在 `projectRoot` 里。带超时参数的 `ToolRegistry` 构造器是包私有的，评测用无参那个（60 秒命令超时），没为测试去放宽生产 API。

## 轨迹指标

报告底部那行是第二层（趋势监控）的雏形，不判断对错，只回答「这版比上版差了没」：平均工具调用次数、工具报错数、触发停滞提醒的次数。每次 attempt 的 `millis` / `rounds` / `toolCalls` 也都进了 JSON。

真要做第二层的话，数据源现成：`~/.paicli/history/raw/*.jsonl` 里已经有几十个真实会话的完整轨迹，带 `actor` / `source` / `metadata` / `sequence` / `timestamp`，不需要新埋点，而且可以对存量回算出 baseline。

## 已知限制

- **样本量仍然偏小**：15 + 6 + 4 = 25 条。比原来的 5 条好得多，但要读出个位数百分点的变化还不够，扩到 50 条以上才稳。
- **`repair` 目前对强模型没有区分度**：GLM-5.2 跑 4/4。它现在只能检测退化，检测不了改进。要留出上限空间就得加更难的 fixture（跨文件、需要先复现、需要读懂既有约定的那种）。
- **`locate` 的问题都是中文、都关于本仓库**，没有覆盖英文提问和陌生代码库。
- **没有 CI**：仓库里没有 `.github/workflows`，所以 `EvalDatasetTest` 也得靠手工触发。这是第一层之外最该补的一环。

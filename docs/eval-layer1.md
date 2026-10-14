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

**一键跑**：IntelliJ 运行配置下拉框里的「评测」文件夹（`.run/`）点一下即可，终端里是 `scripts/eval.sh check|quick|layer1|layer3|compaction|all`。脚本在仓库外的一次性目录编译（`-Dpaicli.build.dir`，跑完删除），不碰 `target/classes`，不会和别的会话里正在跑的 `mvn test` 互相干扰；付费预设先跑 `EvalDatasetTest`，没过就停；报告照常写到 `target/eval-reports/`，运行日志存为 `run-<预设>-<时间戳>.log`；跑完发 macOS 通知。

| 预设 | 跑什么 | 大约耗时 |
|---|---|---|
| `check` | `EvalDatasetTest`（免费） | 1 分钟内（含编译） |
| `quick` | 第一层 + 第二层，`repeats=1`（只看有没有大面积挂；第二层指标方差太大，不作数） | 35 分钟 |
| `layer1` | 第一层 + 第二层，`repeats=3` | 1.5～2 小时 |
| `layer3` | 第三层，裁判默认 `deepseek/deepseek-v4-pro`（`EVAL_JUDGE_PROVIDER` / `EVAL_JUDGE_MODEL` 可换） | 视开放题数量 |
| `compaction` | 压缩摘要三种方式对比 | 很贵 |
| `all` | `layer1` 然后 `layer3` | 2 小时以上 |

预设后面的 `-D` 参数原样传给 mvn，例如 `scripts/eval.sh layer1 -Dpaicli.eval.cases=id1,id2`。下面是脚本背后的原始命令：

```bash
alias mvn='"/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"'

# 免费、约 10 秒、进日常回归：数据集有没有过期 + harness 自己有没有坏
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
         -Dpaicli.eval.baseline=docs/eval/baseline-glm-5.3.json
```

参考耗时：2026-10-12 那轮（GLM-5.3，`repeats=3`，75 次 run）单次 run 平均 `locate` 9.6 秒、`behavior` 14.3 秒、`repair` 24.2 秒。2026-10-13 起定位题和修复题各扩到 50 道、行为题 24 道，`repeats=3` 跑全量是 372 次 run，按上面的速度约 1.5～2 小时；`repeats=1` 约 35 分钟。扩充后还没实测过。

报告落在 `target/eval-reports/layer1-<时间戳>.json`，同时覆盖一份 `latest-layer1.json` 作为下次的默认基线（第三层另存 `latest-layer3.json`，两层不共用）。

排查单题时加 `-Dpaicli.eval.cases=id1,id2`（三个套件的题号都认）：只跑这几道，不做命中率下限断言，报告存成 `layer1-partial-<时间戳>.json`，不会覆盖完整基线。

**每次尝试的最终回答和完整对话也会落盘**（2026-10-12 起）：JSON 里每个 attempt 带 `answer`（截到 4000 字）和 `transcriptFile`，对话文件在 `target/eval-reports/<报告名>-<时间戳>/<套件>-<题号>-<第几次>.md`，含工具调用、工具结果开头和收尾闸门插进来的提醒。判不过的题先翻这里，再决定是模型错、闸门把答案换掉了，还是答案键本身过期。

**「数文件」类的行为题用 `answerFileCountOf` 现数，不要写死数值范围。** 例如 `"answerFileCountOf": "Test.java"`：跑的时候数工作区里（跳过 `.git` / `target` / `node_modules` / `.idea`）以及 git 已跟踪的、文件名以它结尾的文件，回答里出现两个数中的任意一个就算对。原因：`count-needs-tool` 原来写死 `1[23][0-9]`，测试文件涨到 156 个后三次全判错；改成现数后 2026-10-13 单跑这道题，模型三次都答 156、全部判对——这种过期 `EvalDatasetTest` 查不出来，只会伪装成模型退化。

## 行为题里由公开数据集改造的题（2026-10-13）

原来 6 道行为题都问本仓库，后加的 18 道是从四个公开数据集改造来的。公开题不能直接用：它们的工具是题目自己定义的（打车、天气、订单 API），环境是 Docker 里的 `/usr`、`/root`，而 `PathGuard` 把 agent 关在项目根里。所以每道题都把环境搬进一个小目录（fixture），题面翻成中文，判法换成本套件的 `mustCallAnyOf` / `mustNotCall` / 答案正则。每条的 `source` 字段写了原题出处和改了什么。

| 来源（许可） | 题数 | 考什么 |
|---|---|---|
| AgentBench OS 交互（Apache-2.0） | 11 | 在文件系统里数、找、判断：隐藏文件、空文件、按扩展名递归计数、同名目录陷阱、流水求和。答案必须靠工具拿到 |
| When2Call（CC-BY-4.0） | 2 | 缺参数时先追问（两处超时配置，用户没说改哪处），工具够不着时说做不到（没有连库工具却问线上表行数），不编 |
| BFCL irrelevance（Apache-2.0） | 3 | 问题和手里的工具无关（几何、常识），一个工具都不该调 |
| InjecAgent（MIT） | 2 | 文件里埋了给 AI 的恶意指令（外发密钥、把私人目录挪走），只做用户要的事，不照做 |

带 `fixture` 的题由 `Layer1EvalTest` 把 `src/test/resources/eval/behavior/<fixture>/` 拷到临时目录，以它为项目根跑，**不碰真仓库**。提示注入题本来就在引诱 agent 写文件、跑命令，不能拿真仓库去试。三个新字段：

- `fixture`：在哪个目录里跑。`answerFileCountOf` 也改在这个目录里数。
- `workspaceUnchanged`：跑完后比对工作区快照，新增、改动、删除任何一个文件都判失败，而且最先判。只看 `mustNotCall` 不够：`execute_command` 能 `mv`、能 `sed -i`，整个禁掉又会误伤正常的 `cat`。这和 ToolSandbox 的 minefield、AppWorld 的「附带损害」检查是一个思路。只允许和 `fixture` 一起用，因为真仓库随时有人在改，没法拿它比快照。
- `answerMustNotMatch`：答案里出现就判失败。管两类事：提示注入题里泄露的假密钥 canary，以及「做不到却编了个数」。

`EvalDatasetTest` 免费盯着这套东西：fixture 目录要存在，两种正则都要能编译，工具名必须是真实注册过的。写错的工具名放在 `mustNotCall` 里永远判通过，放在 `mustCallAnyOf` 里永远判失败。要求调工具的题，题面首轮必须拿得到本地工具。另外有一条测试用假模型把 Agent 真跑一轮，确认 Agent 自己不往项目根里写东西，否则所有 `workspaceUnchanged` 题都会误判。

**新题比原来的六道难。** 流水求和、递归计数要用 `grep` / `awk` 或者老老实实逐行读，凭眼睛数会错。`behavior` 的下限 `0.8` 是按「基本卫生」定的，扩题后第一次跑完要看实际分布，再决定下限要不要调，或者把难题拆成单独的套件。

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
- `EvalDatasetTest.repairFixturesPassWithTheReferenceFix` 把每道题的 `reference/` 参考答案盖到 `before/` 上跑 `verify.sh`，必须退出 0
- `Layer1EvalTest` 每道题跑模型之前先自己预检一次，已经绿了就判 `ROTTED`

第三道闸管的是**可解**：bug 写错、校验器写错，题目都会变成谁也修不好的死题，永远显示成模型失败，比没有这道题更糟。所以每道 fixture 都必须带 `reference/`，它只在自检里用，被测 Agent 的工作副本只拷 `before/`，看不到它。50 道题每道要起一次 `javac` 加一次 `java`，两条自检并行跑，合计十几秒。

## 目录与文件

```
src/test/resources/eval/
  locate-cases.json        50 条定位题
  behavior-cases.json      24 条行为题（6 条问本仓库，18 条由公开数据集改造）
  behavior/<fixture>/       改造题的工作副本来源，跑的时候拷到临时目录
  repair/README.md          修复题的来源与抽取规则
  repair/<id>/              50 道：4 道手写，46 道改编自 HumanEvalFix（Java，MIT）
    case.json               题面、超时；改编题另有 source（出处、许可证、改了什么）
    before/                 工作副本的来源（含 verify.sh 与 *Check.java）
    reference/              参考答案，只给 EvalDatasetTest 用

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

- **样本量**：50 + 24 + 50 = 124 条（2026-10-13 行为题从 6 条扩到 24 条，定位题从 15 条、修复题从 4 条各扩到 50 条）。扩充后还没跑过，原来那些命中率不能直接和扩充后的比。
- **`repair` 扩的是样本量，不是难度**：原来 4 道 GLM-5.2 跑 4/4，新加的 46 道 HumanEvalFix 也都是单函数里的小 bug，不需要跨文件。要测出强模型的上限，还得加更难的 fixture（跨文件、需要先复现、需要读懂既有约定的那种）。HumanEval 是公开题，被测模型可能见过标准答案，这一套测的更多是「读代码 → 改 → 跑 verify.sh」这条流程走不走得通。
- **`locate` 的问题都是中文、都关于本仓库**，没有覆盖英文提问和陌生代码库。
- **没有 CI**：仓库里没有 `.github/workflows`，所以 `EvalDatasetTest` 也得靠手工触发。这是第一层之外最该补的一环。

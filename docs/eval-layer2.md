# 第二层评测：成本、效率、健康度

## 这层解决什么

第一层回答「对不对」。它全绿的时候，下面这些事一件都不会说：

- 同样的题，轮数从 8 涨到 20
- token 从 3k 涨到 35k
- cache 命中率从 90% 掉到 20%
- 模型是被安全阀勒令停手才交的答案，而那个答案看起来是完整的

第二层就是量这些。**它只报告，永远不让构建失败**——轮数翻倍值得看一眼，但它不一定是 bug，可能是提示词改了、可能是换了模型。让它红会训练出「忽略红色」的习惯，那会连累第一层的对错判定一起失去可信度。

## 数据从哪来：评测跑，不是生产日志

这是这层唯一需要想清楚的决定。

生产日志里每次任务都不一样。轮数从 8 涨到 20，绝大部分原因是「这次的活更难」，不是 agent 变差了。那种指标看多了只会学会忽略它。

评测集的题是**固定**的（2026-10-15 起第一层 248 道：定位 100、行为 48、修复 100）。同一道题上次 8 轮这次 20 轮，那就是真的退化，而且能直接点到是哪一题、当时调了什么工具。

所以第二层挂在第一层的评测跑上，不是一个独立的日志分析器。跑第一层就自动产出第二层，不需要额外命令。

### 顺便记录：生产账本现在撑不起这件事

`~/.paicli/history/raw/` 下的会话账本看起来像个现成的数据源，实际不是。2026-09-21 实测：

| | 实际 |
|---|---|
| 会话数 | 40 |
| 总事件数 | **307**（最大的单个会话 60 条，12 个会话只有 1 条） |
| 总工具调用 | 53 次 |
| `metadata` | **全空**，307 条记录里一个键都没有 |

`ConversationLedger.appendEvent`（唯一能写 metadata 的入口）只用在 `history_clear` / `compaction` / `view_image_prune` 三个基础设施事件上。**token 用量、这一轮怎么结束的、工具跑了多久，全都没落盘。**

要让生产侧也能算这些指标，得往账本补埋点。那会改 production 代码、要按联动规则同步三份文档、而且收益要等数据积累几周才看得见，所以单独拆出去做，不和第二层主体混在一起。

## 取数口：本来就在那儿

第二层**没有改一行 production 代码**。

`AgentBudget` 一直在累计 input / output / cached token；`Agent.pushStatus()` 每轮把它们连同预估成本、耗时、上下文占用一起推给 `Renderer.updateStatus`。之前 harness 用的 `SilentRenderer` 把这些整个扔掉了，所以看起来「要拿 token 就得改 production」——其实只需要接住。`RecordingRenderer` 就是干这个的。

两个取值规则：

- **累计量取最后一次推送**（token、成本）：它们单调增长，最后一次就是总量
- **上下文占用取最大值**：它会随压缩回落，中间的峰值才是「这一轮最挤的时候有多挤」，也才是压缩阈值该不该调的依据

> `StatusInfo` 有个字段叫 `totalTokens`，装的其实是 `estimateCurrentContextTokens()`，也就是当前上下文占用，不是 input+output 累计。看 `StatusInfo.tokens(...)` 的参数顺序就明白了。改这块时别被名字骗了。

## 指标

**成本**：input / output / cached token、预估成本、cache 命中率

**效率**：轮数、工具调用次数、墙钟耗时、**空转轮数**

**健康度**：工具报错率、停滞提醒触发率、**安全阀收尾率**、上下文峰值占用

### 空转轮数

= 第一次**成功**的工具调用发生在第几轮。前面那些轮就是烧掉的。

参数给错、搜了个空关键词、读了个不存在的路径——这些都不算错误答案，第一层看不见，但它们实打实地烧 token 和时间。

压根没调工具的题记成 `n/a`（`-1`）而不是 0。不需要工具的任务被记成「0 轮空转」会把它算进均值里，让这个指标变甜。

### 安全阀收尾率

安全阀触发时没有独立的账本事件，但 `finalizePartialResult` 会往历史里追加一条以 `执行预算安全阀已触发：` 开头的消息，和停滞提醒是同一个套路。认这个前缀就能区分「正常答完」和「被勒令停手、只交了部分结果」。

**后者的答案看起来是完整的**，只看命中率永远看不见。

## 漂移检测：阈值是量出来的

报的不是绝对值，是相对基线的显著变化。判据要求**相对变化和绝对变化都够大**：

- 只看相对，轮数 2→3 会报成 +50%，全是噪音
- 只看绝对，token 从 200k 涨到 210k 会被忽略

| 指标 | 绝对下限 | 相对倍数 |
|------|---------|---------|
| 轮数 | 3 | 1.5× |
| 工具调用 | 3 | 1.5× |
| token | 2000 | **2.0×** |
| 耗时 | 10s | **2.0×** |

token 和耗时用更松的 2.0 倍，是因为**实测**出来的：同一道题连跑两次（都是 `repeats=1`），token 自然波动到过 +59% 和 +92%，耗时到过 +54%。原因是这两个指标都被「这次多调了一次工具」放大——多一轮工具结果，后续每一轮的 input 都跟着涨。轮数和工具调用次数本身是结构性的，波动小，所以用 1.5 倍。

**即便如此，`repeats=1` 仍然会有假阳性。** 第二层要读得出信号，`repeats` 至少 3——中位数能把「偶尔多绕一圈」那次挤掉。

### 聚合用中位数不用均值

一次网络重试或一次超时就能把均值拉飞，中位数不受单个离群点影响。在 `repeats=3` 这种小样本上，这个差别足以决定一条告警是真是假。

### 换模型时不比

跨模型比 token 和轮数没有意义。基线 JSON 里存了 provider 和 model，对不上就直接跳过漂移检测并说明原因。

## 怎么跑

第二层不需要单独的命令，跑第一层就有：

```bash
alias mvn='"/Applications/IntelliJ IDEA.app/Contents/plugins/maven/lib/maven3/bin/mvn"'

# 免费自检（含第二层的漂移规则）
mvn test -Dtest=EvalDatasetTest -DskipTests=false

# 建基线：第二层要 repeats>=3 才读得出信号
mvn test -Dtest=Layer1EvalTest -DskipTests=false -Dpaicli.eval=true -Dpaicli.eval.repeats=3

# 之后每次跑都会自动和 target/eval-reports/latest-layer1.json 比
mvn test -Dtest=Layer1EvalTest -DskipTests=false -Dpaicli.eval=true -Dpaicli.eval.repeats=3

# 和钉死的基线比（推荐：latest-layer1.json 会被 mvn clean 清掉）
mvn test -Dtest=Layer1EvalTest -DskipTests=false -Dpaicli.eval=true \
         -Dpaicli.eval.repeats=3 -Dpaicli.eval.baseline=docs/eval/baseline-glm-5.3.json
```

> **`mvn clean` 会删掉 `target/eval-reports/latest-layer1.json`。** 想要一条能长期对比的基线，把某次满意的报告复制到 `target/` 之外，用 `-Dpaicli.eval.baseline` 指过去。
>
> 仓库里钉了一条：`docs/eval/baseline-glm-5.3.json`，是 2026-10-12 那轮完整的第一层（glm-5.3，repeats=3，25 题命中 24 题）。唯一没过的 `count-needs-tool` 是答案键写死了数值范围，之后改成了现数（`answerFileCountOf`），所以拿它对比时这道题显示「变好」是数据集修复，不是模型进步。10-13 题集扩到 124 道、10-15 再扩到 248 道后，基线里没有的 223 道新题在对比里只会显示成「新增」，要有可比的基线得在新题集上重跑一轮再钉。另外 10-15 收紧了 4 道旧行为题的答案正则、把 3 道无关题改成「一个工具都不许调」，这 7 道和旧基线比出来的变化可能是判法变严，不是模型变差。

## 输出长什么样

```
第二层：成本 / 效率 / 健康度（每题多次采样取中位数）
------------------------------------------------------------------------------------------------
CASE                                in     out  cache    轮   工具   空转      耗时       成本
readonly-question-no-write         18k     108    53%    3    2    0   20.0s  ¥0.0546
list-dir-not-guess                 10k      91    98%    2    1    0    3.6s  ¥0.0121
explain-needs-read                 34k     937    72%    4    4    0   19.5s  ¥0.0847
------------------------------------------------------------------------------------------------
合计 in 128k / out 2210   工具报错率 0.0% (0/16)   停滞提醒 0/6 次 run   安全阀收尾 0/6 次 run
上下文峰值占用 1%

指标漂移（只报告，不让构建失败）：
  ↑ 变贵/变慢  explain-needs-read 轮数 1→4 (+300%)
  ↑ 变贵/变慢  explain-needs-read token 3038→34.6k (+1038%)
  ↓ 变省/变快  whitelist-lookup 轮数 12→3 (-75%)
```

成本只有 `deepseek` 和 `glm` 有——`TokenUsageFormatter.estimatedCostCny` 只覆盖这两家，别的 provider 显示 `-`。token 数本身是全 provider 通用的。

## 文件

```
harness/RecordingRenderer.java   接住状态栏推送（取代原来的 SilentRenderer）
harness/TurnMetrics.java         单轮指标、中位数聚合、漂移比较
harness/Trajectory.java          安全阀收尾识别 + 空转轮数
harness/EvalReport.java          指标表、JSON 落盘、漂移检测
```

第二层的判定规则全部有免费测试盯着（`EvalDatasetTest` 里的后 7 条），包括「基线缺指标时安静跳过、不要拿 0 当基线」——那会把每一条都报成无穷倍增长。

## 已知限制

- **`repeats=1` 的漂移结果不可信**，前面说过原因。要么用 3，要么忽略 token 和耗时两栏的告警。
- **上下文峰值占用目前一直是 1%**：评测题都很短，压不到压缩阈值。这个指标要在长任务上才有意义，现在只是把管道接通了。
- **成本估算只覆盖两家 provider**，换 provider 就没有人民币数字。
- **和生产真实负载脱节**：固定题集反映不了用户实际怎么用。要补这一块，得先给生产账本补埋点，见前面「生产账本现在撑不起这件事」。

# 修复题 fixture

每道题一个目录：

- `case.json`：`id`、给被测 Agent 的 `prompt`、判定超时 `timeoutSeconds`。从公开数据集改编的题另有 `source`，写明出处、许可证和改了什么。
- `before/`：评测时整个拷到临时目录，被测 Agent 以它为项目根干活。`verify.sh` 和 `*Check.java` 是判分用的，判定前会从这里覆盖回去，Agent 改了也没用。
- `reference/`：参考答案，只放改过的文件。只给 `EvalDatasetTest` 用（盖到 before 上必须能通过），被测 Agent 的工作副本里没有它。

`hef-<题号>-<函数名>` 这 76 道改编自 HumanEvalFix（[HumanEvalPack](https://huggingface.co/datasets/bigcode/humanevalpack) 的 Java 子集，MIT）。抽取规则：

- 只用表现为「输出不对」的题，死循环的题自检会一直卡到超时。第一批抽取时排除了修之前会死循环或栈溢出的 4 道；第二批复查剩下的题，修之前会死循环的是 Java/10、39、76，同样不收。
- 按 bug 类型均衡、每类按题号均匀取，不挑题。2026-10-13 第一批 46 道：值用错、漏逻辑、多余逻辑、运算符用错、变量用错各 8 道，函数用错 6 道；2026-10-15 第二批 30 道：值用错、漏逻辑、多余逻辑各 6 道，运算符用错、变量用错各 5 道，函数用错剩下的 2 道全收（这一类一共只有 8 道）。
- 2026-10-15 把全部 76 道和数据集原文逐字比对过：`before/Solution.java` = `prompt + buggy_solution`，`reference/Solution.java` = `prompt + canonical_solution`，`SolutionCheck.java` = 原测试类（`Main` 改名，前面补上题面的 import），一字不差。

改造方式：带文档注释的题面拼上有 bug 的实现，成为 `Solution.java`；原测试类 `Main` 改名 `SolutionCheck` 作为校验器；`reference/` 放标准答案。

另外 24 道是手写的：

- 早期 4 道（`ansi-display-width`、`clamp-off-by-one`、`csv-empty-fields`、`pass-rate-denominator`）：题面点名了类和方法。
- 2026-10-15 的 20 道：题面只描述现象（「发票总额比明细手算的少 1 分钱」「北京时间早上 8 点以前的事件被算到前一天」），不点名文件；每道 2～4 个源文件，要从现象定位到出错的那个类，有的还得先复现或读懂代码里写好的约定才改得对。
  `backoff-overflow`、`calc-left-assoc`、`config-precedence`、`csv-doubled-quotes`、`date-range-inclusive`、`dedup-window-units`、`discount-order`、`html-escape-order`、`interval-merge-sort`、`invoice-cent-rounding`、`json-control-chars`、`lru-access-order`、`pagination-last-page`、`path-traversal-guard`、`reservation-idempotent`、`semver-compare`、`signup-email-validation`、`timezone-day-bucket`、`token-bucket-refill`、`word-count-punctuation`。

加新题：`before/` 里放有 bug 的代码、`XxxCheck.java` 校验器和 `verify.sh`（照抄现有的，要有执行权限：题面让模型自己跑它，自检会查），`reference/` 里放修好的文件，然后跑 `mvn test -Dtest=EvalDatasetTest -DskipTests=false`，确认修之前会失败、换上参考答案能通过。**自检只看退出码，编译不过也算「修之前失败」**，所以还要自己看一眼失败输出，确认是断言失败而不是编译错误。

校验器里别写 `\u` 开头的字样，注释里也不行：Java 在词法分析之前就处理 unicode 转义，`\u00XX` 这种不完整的写法会直接编译失败。

# Verification — 2026-11-12

## Automated regression

- 定向回归：WorkflowCommandsTest、PaiCliCompleterTest、CliCommandParserTest、MainInputNormalizationTest、WorkflowSkillsTest、TurnInputTypesTest、SkillMidRunInjectionTest，`-DskipTests=false`，114 tests，0 failures / errors / skipped。
- 常规回归：`mvn -B test -Pquick -Djava.awt.headless=true`，1283 tests，0 failures / errors，10 平台相关跳过。含本地 HTTP 模拟服务，在允许绑定端口的环境运行。
- `mvn -B package -Dmaven.test.skip=true` 成功。测试单独执行，打包成功不代替回归结果。

首次新增测试曾错误地将 search-only TrustedUrlContext 当成原文 URL 集合；修正为检查 ToolExposure.groundedUrls 后上述回归全部通过，生产授信逻辑未改变。

## Packaged runtime

- 对项目 `target/yagent-1.0-SNAPSHOT.jar` 运行独立命令 smoke：使用真实 JLine DefaultParser / PaiCliCompleter 检查 2 个主入口、4 种补全前缀、28 个阶段/别名路由，以及对应 load_skill 文件可完整读取。
- 运行现有全局入口 `yagent wechat help`，触发源码检测和隔离缓存重打包；命令正常退出，未启动微信连接或模型请求。
- 对 `~/.cache/yagent/current.jar` 重复同一 smoke 通过。新缓存指向 `yagent-20261112-191819.jar`。
- 16 个命令相关 class 在项目包与本机启动包一致，31 个工作流资源（含路由模板）与源码逐字节一致。
- 已有进程仍需退出重开；没有真实模型端到端执行所有阶段。legacy Lanterna TUI、Runtime API、微信保留自然语言使用技能。

## Specification

- `OPENSPEC_TELEMETRY=0 openspec validate expose-workflow-commands --strict --no-interactive` 通过。
- 任务已实现并验证，规格补充可发现命令与输入/策略边界两个要求。
- `openspec archive expose-workflow-commands --yes --json` 完成，归档为 `2026-11-12-expose-workflow-commands`，两个要求同步到主规格。
- 归档后 `openspec validate --all --strict --no-interactive`：1 passed / 0 failed；`openspec list --json` 无进行中变更，`git diff --check` 通过。

本机临时日志在 `/private/tmp/yagent-workflow-commands-{targeted,quick,package}.log`，smoke 源码与编译产物在 `/private/tmp/yagent-workflow-commands/`。

# 验证记录

日期：2026-11-11。环境：macOS、Java 21（编译目标 17）、IntelliJ 内置 Maven、OpenSpec 1.17.0。

## 针对性测试

```bash
mvn test -Dtest=WorkflowSkillsTest,MainHeadlessAgentTest,SkillBuiltinExtractorTest,SkillRegistryTest,LoadSkillToolTest,SkillFilesTest,SkillMidRunInjectionTest,WechatPolicyDeciderTest -DskipTests=false -Djava.awt.headless=true
```

41 项通过，0 失败、0 错误。覆盖技能资源完整提取和读取预算、加载正文和参考文件、覆盖与禁用、工作区/缓冲隔离、提取失败降级、同一次 headless run 的三轮模型交互，以及微信的参考文件边界和命令拒绝。

模型使用本地测试替身，无真实 LLM 请求。未将这项验证描述为所有 provider 的端到端模型行为验证。

## 常规回归

```bash
mvn test -Pquick -Djava.awt.headless=true
```

1276 项，0 失败、0 错误，10 项 Linux 专属测试在 macOS 上跳过。首次沙箱内运行被禁止绑定本机 HTTP 模拟服务端口，随后获准在沙箱外重跑成功。日志与审计输出重定向到任务临时目录。

## 成品验证

```bash
mvn clean package -DskipTests=true -Djava.awt.headless=true
```

干净打包成功，产物为 `target/yagent-1.0-SNAPSHOT.jar`。测试已在前面的独立步骤执行，打包步骤本身跳过测试。

用成品 jar 的 SkillRuntime 在临时 home 中初始化：openspec / superpowers 均以 builtin 来源加载，28 个附带文件全部可读取且无截断。另对比 jar 中 30 个新技能资源与源码，逐字节一致。OpenSpec explore 两部分拼接后与官方原文逐字节一致。

## OpenSpec

`OPENSPEC_TELEMETRY=0 openspec validate integrate-workflow-skills --strict --no-interactive` 通过。
CLI 的 status 和 instructions apply 均能识别本变更，所有 8 个任务已完成。
`openspec archive integrate-workflow-skills --yes --json` 成功，新增 5 条正式规格需求，归档到
`openspec/changes/archive/2026-11-11-integrate-workflow-skills/`。

归档初次生成的主规格 Purpose 是 CLI 占位文字，严格全量校验将它报告为失败；已填写真实用途，
`OPENSPEC_TELEMETRY=0 openspec validate --all --strict --no-interactive` 再次校验为 1 通过、0 失败。
这条归档后检查已补进 OpenSpec 适配说明，随后重跑 WorkflowSkillsTest 的 5 项测试并打包通过。

## 范围边界

不包含真实微信收发、真实 LLM 的自动流程选择或 Superpowers 视觉插件验证。只读探索子 Agent 的能力未扩大。微信可读取技能，运行 CLI 仍需要现有精确命令白名单。

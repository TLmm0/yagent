# Proposal

## Why

上一项变更让 yagent 能发现和加载 OpenSpec、Superpowers，但没有注册工作流命令。用户在输入 `/` 时找不到入口，也无法直接选择提案、实施或调试阶段。

## What Changes

- 默认 CLI 增加 `/openspec`、`/superpowers` 帮助入口和阶段命令。
- 支持 `/opsx:<阶段>`、`/superpowers:<阶段>` 及 write-plan / execute-plan 兼容别名，联动解析、帮助和补全。
- 工作流命令选择已有技能及参考文件，复用同一个主 Agent、只读规划和审批机制。
- 保留原始用户输入与展开输入的类型边界；禁用或缺失技能、未知阶段在本地给出提示。
- 更新内置适配说明、缓存版本、使用文档及运行包。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `workflow-skills`: 增加可发现的阶段命令与原生执行路由。

## Impact

涉及 CliCommandParser、InteractiveSession、SlashCommandCatalog、PaiCliCompleter、新的 WorkflowCommands 和内置提示模板。入口范围为默认 inline / plain CLI；Runtime API、微信和 legacy Lanterna TUI 保持通过自然语言使用技能。无需新增 Maven 依赖，也不安装其它宿主插件。

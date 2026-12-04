## ADDED Requirements

### Requirement: Discoverable workflow commands

yagent SHALL 在默认 inline / plain CLI 提供 /openspec 和 /superpowers 帮助入口、阶段命令及其补全；帮助、解析与补全必须保持一致。

#### Scenario: Discover commands from the input box
- **WHEN** 用户输入 / 并查看补全
- **THEN** 可发现 /openspec 和 /superpowers；输入对应主命令与空格后可补全具体阶段

#### Scenario: Use a namespaced alias
- **WHEN** 用户提交 /opsx:propose、/superpowers:write-plan 或 /superpowers:execute-plan
- **THEN** 分别路由到 openspec propose、superpowers plan 或 superpowers execute，且相应别名可按前缀补全

#### Scenario: Ask for help or submit an unavailable workflow
- **WHEN** 用户提交裸主命令、未知阶段，或尝试使用缺失/禁用的技能
- **THEN** 在本地展示帮助或可操作的错误提示，不发起模型请求

### Requirement: Workflow routing preserves input and tool policies

yagent SHALL 仅从 SubmittedInput 选择工作流，将阶段说明与引用展开内容作为 ExpandedInput 交给既有主 Agent 链路；工作流不得改变用户原文授信、技能覆盖和工具策略。

#### Scenario: Run a selected phase
- **WHEN** 用户提交 /superpowers debug 及任务
- **THEN** 主 Agent 收到 superpowers 与 systematic-debugging 参考路径的指引，调用 load_skill 后同一次 run 可获得技能正文

#### Scenario: Expand an untrusted file
- **WHEN** 命令中的 @ 引用内容包含另一个工作流命令或未由用户原文提供的 URL
- **THEN** 路由保持原命令阶段，展开内容的 URL 不因此获得用户原文授信，模板占位符样式的原文也不被再次解析

#### Scenario: Try to write while planning
- **WHEN** 工作流在 /plan 规划阶段调用写入工具
- **THEN** 现有范围策略以 TOOL_OUT_OF_SCOPE 拒绝调用，不创建目标文件

#### Scenario: Override the bundled skill
- **WHEN** 当前项目或用户已覆盖同名工作流技能
- **THEN** 仍遵循实际加载的技能正文和文件清单，不为读取内置参考而绕过覆盖

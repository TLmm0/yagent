# workflow-skills Specification

## Purpose

让 yagent 在交互式、后台和微信会话中发现并按需使用 OpenSpec 与 Superpowers 工作流，复用现有工具和权限机制，将规格管理、受控实施和验证连接起来，并保持参考材料可审计、会话上下文彼此隔离。

## Requirements

### Requirement: Bundled workflow skills

yagent SHALL 随 jar 提供名为 openspec 和 superpowers 的内置技能，保留官方工作流来源、版本和许可证，并在已初始化的主 Agent 技能索引中展示。

#### Scenario: Start a main Agent session
- **WHEN** 交互式 CLI、Runtime API / headless 或微信创建主 Agent 会话
- **THEN** 两个内置技能可被发现，除非被用户禁用或同名用户/项目技能覆盖

### Requirement: Progressive workflow loading

yagent SHALL 在 load_skill 成功后的同一次 run 的下一次模型调用前注入适配正文，并通过 load_skill 的 file 参数读取完整的已打包参考文件；每个资源必须符合既有读取预算。

#### Scenario: Read a workflow without another user turn
- **WHEN** 模型加载 openspec 后读取 references/openspec-propose.md
- **THEN** 正文在下一次模型调用前出现，参考内容作为工具结果直接返回，无需等待用户再次输入

#### Scenario: Read a long workflow
- **WHEN** 上游参考原文超过单文件 20000 字符预算
- **THEN** 打包时拆成明确标注顺序的文件，每部分可完整读取，不能用静默截断冒充全文

### Requirement: Workspace and session isolation

yagent SHALL 保留内置 < 用户级 < 项目级的同名覆盖和用户禁用状态，项目技能来自当前会话的 workspace，每个会话使用独立的注入缓冲。

#### Scenario: Multiple workspaces
- **WHEN** 两个工作区分别创建会话，其中一个覆盖 openspec
- **THEN** 覆盖只影响该工作区，且一个会话加载的正文不会进入另一个会话的缓冲

#### Scenario: Builtin cache is unavailable
- **WHEN** 内置缓存无法解压
- **THEN** 系统报告警告，仍能加载有效的用户级或项目级技能

### Requirement: Existing tool policies remain effective

yagent SHALL 允许微信加载和读取技能，同时保留参考文件目录边界和微信 execute_command 白名单，技能内容不得绕过这些策略。

#### Scenario: Read a workflow in WeChat
- **WHEN** 微信模型调用 load_skill 读取 superpowers 的 TDD 参考文件
- **THEN** 允许读取已启用技能的该文件

#### Scenario: Attempt to escape a skill directory
- **WHEN** load_skill 的 file 参数通过 .. 指向另一技能或目录
- **THEN** 拒绝读取

#### Scenario: Run OpenSpec without a WeChat command rule
- **WHEN** 微信模型调用 execute_command 执行未加入白名单的 openspec 命令
- **THEN** 命令被微信策略拒绝，不能因已加载技能而放行

### Requirement: Native workflow adaptation

yagent SHALL 在适配正文中明确真实工具映射、OpenSpec CLI 前置条件、只读规划限制，以及 Superpowers 的文本流程支持范围。

#### Scenario: Execute an implementation plan
- **WHEN** 使用 Superpowers 实施已批准的计划
- **THEN** 实现由主 Agent 进行；仅有只读探索能力的 spawn_agent 不被当成实现或测试执行器

#### Scenario: Use both frameworks
- **WHEN** 已有 OpenSpec 变更并使用 Superpowers 辅助实施
- **THEN** 沿用该变更的设计、任务和验收，不要求另建一份重复计划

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

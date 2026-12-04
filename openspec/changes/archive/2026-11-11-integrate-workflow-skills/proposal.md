# Proposal

## Why

用户希望 yagent 产品自身能加载和使用 OpenSpec、Superpowers。当前仅有 web-access 与 better-harness 两个内置技能，Runtime API、微信入口还没有初始化技能运行时，直接安装其它客户端的插件不能满足需求。

## What Changes

- 随 jar 提供 openspec、superpowers 两个适配技能和固定版本的官方参考文件、许可证。
- 统一交互式、Runtime API / headless、微信入口的技能初始化，保留三层覆盖与独立注入缓冲。
- 微信允许只读的 load_skill，命令和 MCP 白名单维持原有行为。
- 初始化本仓库 OpenSpec，记录项目上下文和当前变更。

## Capabilities

### New Capabilities

- `workflow-skills`: yagent 的内置开发工作流加载、渐进读取、跨入口接线与平台适配。

### Modified Capabilities

无。

## Impact

涉及 skill 资源与初始化、三个主 Agent 启动入口、微信工具策略和相应测试。OpenSpec CLI 是外部依赖（验证版本 1.17.0），不增加 Maven 运行依赖。Superpowers 原文使用 7.0.2 的固定 commit；不安装其插件 hooks、视觉服务或实现子 Agent 运行器。不新增斜杠命令。

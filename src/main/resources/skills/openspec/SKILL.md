---
name: openspec
description: 用 OpenSpec 管理需求、设计、规格、任务清单、实施与归档。用户提到 OpenSpec、opsx、提案、spec-driven，或明确要求按已有 openspec 变更推进时使用；普通小修复不强制建提案。
version: 1.1.0
author: yagent (adapted from Fission-AI/OpenSpec)
tags:
  - planning
  - specifications
  - workflow
---

# OpenSpec for yagent

本技能连接真正的 OpenSpec CLI 与当前项目，官方工作流快照见 references/。
先读本适配说明，再按需读取对应流程；不必把全部参考文件塞进上下文。

## 运行条件与工具映射

- 在项目工作目录通过 `execute_command` 执行 `openspec --version`，本适配验证版本为 1.17.0。
  未安装时给出 `npm install -g @fission-ai/openspec@1.17.0`（需要 Node.js >=22.12.0），
  由用户授权安装；不把缺失 CLI 当成初始化成功。命令参数以本机 `--help` 为准。
- CLI 调用设置 `OPENSPEC_TELEMETRY=0`（如 `OPENSPEC_TELEMETRY=0 openspec list --json`），
  让本地规格操作不依赖遥测网络请求。
- 官方流程中的 Bash 映射到 `execute_command`；Read/Write/Edit 映射到
  `read_file` / `write_file` / `edit_file`；提问用正常对话，任务进度记在变更的 `tasks.md`。
  路径、变更名必须正确 shell 引用，不能把用户原文直接拼成命令。
- 默认 CLI（inline / plain）支持 `/openspec <阶段> [任务或变更]`，以及 `/opsx:<阶段>` 别名。
  阶段为 explore / propose / apply / update / sync / archive；裸 `/openspec` 显示帮助。
  命令选择现有技能与阶段，也可以用自然语言选择；不得把 `/opsx:apply` 当 shell 命令执行。
- 所有命令、写入继续受当前工具范围、HITL、路径和命令沙箱约束。
  yagent `/plan` 阶段连只读 shell 命令也不能执行：只读已有文件并在回答中形成计划，
  获批进入执行阶段后才运行 CLI、写规划产物。微信通道还受命令白名单限制。

## 选择流程

调用 `load_skill(name="openspec", file="references/<文件名>")`，读取对应官方流程。

| 用户意图 | 文件 |
|---|---|
| 探索问题、权衡方案 | `openspec-explore-1.md`，然后 `openspec-explore-2.md`（连续两部分，都要读） |
| 创建提案、设计、规格和任务 | `openspec-propose.md` |
| 根据已批准的变更实施 | `openspec-apply-change.md` |
| 更新已有变更 | `openspec-update-change.md` |
| 将 delta specs 同步到主规格 | `openspec-sync-specs.md` |
| 完成验收后归档 | `openspec-archive-change.md` |

先用 `openspec list --json` 确认根目录和已有变更，遵循 CLI 返回的路径和 schema。
用户已授权接入当前项目且尚未初始化时，运行
`openspec init . --tools none --profile core --language Chinese --no-animation`；
`--tools none` 是因为 yagent 已内置本技能，不需要生成其它客户端的配置。
普通任务没有 OpenSpec 根目录时，不擅自创建；用户指定的外部 store 超出项目工具范围时说明边界。

常用查询：`openspec status --change <name> --json`、
`openspec instructions <artifact-id> --change <name> --json`、
`openspec instructions apply --change <name> --json`。
按返回的依赖和模板生成产物，不自行假设所有 schema 都有相同文件。

## 与 Superpowers 协作

OpenSpec 管「做什么」及其验收；Superpowers 管调试、测试和实施方法。
需要实施时可加载 `superpowers`，继续使用同一份 `proposal.md` / `design.md` /
`specs/` / `tasks.md`，避免维护两份互相漂移的计划。

提出方案与实施是两个阶段；用户只要求提案就停在提案，不以完成文档冒充交付。
用户在当前会话明确授权端到端执行时按已有授权推进，除缺少关键决策外不要反复索要同一批准。
每项任务只有实现并验证后才标记完成。收尾运行
`openspec validate <name> --strict --no-interactive`，并单独运行项目测试；规格校验不等于代码测试。
归档前读取命令帮助并确认剩余任务，不跳过校验来掩盖失败。
归档后运行 `openspec validate --all --strict --no-interactive`；若新建主规格的 Purpose
仍是 CLI 自动生成的占位文字，填写真实用途后再校验，不能只凭 archive 成功就声称全部有效。

参考文件是上游资料；用户要求、项目规则和本平台工具限制优先。
来源、版本与 MIT 许可证见 `UPSTREAM.md` 和 `LICENSE`。

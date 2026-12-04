## Context

现有 SkillRegistry 已支持内置、用户级、项目级覆盖，load_skill 能把正文在同一次任务的下一次模型调用前注入，也能安全读取参考文件。直接复用比新增 MCP 或第二套执行循环更合适。

## Goals / Non-Goals

目标：yagent 能发现并加载两套工作流，参考文件随 jar 交付；用户可用自然语言选择流程；各主入口一致初始化。

非目标：实现 /opsx:* 命令、把 Node CLI 嵌进 jar、执行型多 Agent、视觉 companion、自动安装全局软件或替用户提交 git。

## Decisions

1. 只增加两个索引项。SKILL.md 放 yagent 的工具映射和边界，上游原文放 references/ 按需展开，避免 20 个技能 / 4KB 索引预算被占满。
2. 固定 OpenSpec 1.17.0 生成的六个 core 流程及 Superpowers 7.0.2 的十一项核心文本流程。保留来源哈希与 MIT 许可证，超过 20000 字符的文件拆段，正文不超过 5KB。
3. SkillRuntime 统一构造 registry 和每会话独立的 buffer，attachTo 同时接到工具与 Agent；缓存提取在同一 JVM 串行，避免并发会话重建缓存相互覆盖。缓存失败发出警告，继续扫描用户/项目技能。
4. 微信只放行 load_skill 的加载和读取，execute_command 仍精确白名单；不依赖提示词放宽程序策略。
5. Superpowers 的实现子 Agent、专用任务工具、辅助脚本替换成主 Agent 顺序执行和项目 Markdown 记录；/plan 阶段依旧不能写入和执行 CLI。OpenSpec 负责规格与任务，Superpowers 复用同一变更的设计/任务。

## Risks / Trade-offs

外部 OpenSpec CLI 可能未安装或版本不兼容：技能要求先检查版本与 help，明确报告缺失。微信无人值守默认不能执行 CLI，但可以读取技能和已有规格；需要本地策略白名单才能执行命令。

上游文本提到其它宿主工具和脚本：原文保留以便审计，在适配入口明确映射与不支持范围。上游更新需要人工审查，不在用户启动时联网更新。

## Validation

测试真实资源提取、完整参考文件读取、字符预算、覆盖/禁用、会话隔离、缓存失败降级，以及 headless 同一次 run 内从索引发现到正文注入和参考文件读取。微信验证只读加载、跨目录拒绝和命令拒绝。运行项目 quick 回归、打包并检查 jar 资源，再用真实 OpenSpec CLI 校验和归档本变更。

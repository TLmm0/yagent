package com.paicli.cli;

import com.paicli.prompt.PromptRepository;
import com.paicli.skill.SkillRegistry;
import com.paicli.tool.ExpandedInput;
import com.paicli.tool.SubmittedInput;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 工作流命令只选择技能和阶段，执行仍走同一条 Agent / Plan / HITL 链路。 */
final class WorkflowCommands {
    record Workflow(String skill, String action, String description, List<String> references) {}
    record Prepared(Workflow workflow, String message) {
        boolean runnable() { return workflow != null; }
    }

    private static final List<Workflow> WORKFLOWS = List.of(
            new Workflow("openspec", "explore", "探索需求与方案", List.of(
                    "references/openspec-explore-1.md", "references/openspec-explore-2.md")),
            openspec("propose", "创建变更提案、规格与任务", "propose"),
            openspec("apply", "实施已有变更", "apply-change"),
            openspec("update", "更新已有变更", "update-change"),
            openspec("sync", "同步变更规格", "sync-specs"),
            openspec("archive", "验证并归档变更", "archive-change"),
            superpowers("brainstorm", "澄清需求与设计方案", "brainstorming"),
            superpowers("plan", "编写实施计划", "writing-plans"),
            superpowers("execute", "按计划顺序实施", "executing-plans"),
            superpowers("debug", "复现问题并定位根因", "systematic-debugging"),
            superpowers("tdd", "按 TDD 实现或修复", "test-driven-development"),
            superpowers("review", "审查变更与需求的一致性", "requesting-code-review"),
            superpowers("verify", "核实完成情况与测试证据", "verification-before-completion")
    );

    private WorkflowCommands() {}

    static boolean isWorkflowCommand(String input) {
        String token = split(input)[0].toLowerCase(Locale.ROOT);
        return token.equals("/openspec") || token.equals("/opsx")
                || token.equals("/superpowers") || token.equals("/superpower")
                || token.startsWith("/opsx:") || token.startsWith("/superpowers:");
    }

    static boolean isNamespacedAlias(String command) {
        return command.startsWith("/opsx:") || command.startsWith("/superpowers:");
    }

    static Prepared parse(String input) {
        String[] command = split(input);
        String token = command[0].toLowerCase(Locale.ROOT);
        String skill = token.startsWith("/superpower") ? "superpowers" : "openspec";
        if (!isWorkflowCommand(input)) {
            return new Prepared(null, "❌ 未知工作流命令: " + command[0]);
        }
        String[] arguments = split(command[1]);
        int colon = token.indexOf(':');
        String action = colon >= 0 ? token.substring(colon + 1) : arguments[0].toLowerCase(Locale.ROOT);
        String task = colon >= 0 ? command[1] : arguments[1];
        if (action.isEmpty() || isHelp(action) || isHelp(task.trim())) {
            return new Prepared(null, help(skill));
        }
        if (skill.equals("superpowers")) {
            action = switch (action) {
                case "write-plan" -> "plan";
                case "execute-plan" -> "execute";
                default -> action;
            };
        } else if (action.equals("sync-specs")) {
            action = "sync";
        }
        for (Workflow workflow : WORKFLOWS) {
            if (workflow.skill().equals(skill) && workflow.action().equals(action)) {
                return new Prepared(workflow, null);
            }
        }
        return new Prepared(null, "❌ 未知 " + skill + " 阶段: " + action + "\n" + help(skill));
    }

    static Prepared resolve(String input, SkillRegistry registry) {
        Prepared prepared = parse(input);
        if (!prepared.runnable()) return prepared;
        String name = prepared.workflow().skill();
        if (registry == null || registry.findAnySkill(name) == null) {
            return new Prepared(null, "❌ Skill 未找到: " + name + "；请更新 yagent，或用 /skill reload 重新扫描。");
        }
        if (registry.findSkill(name) == null) {
            return new Prepared(null, "⏸️ Skill 已禁用: " + name + "；用 /skill on " + name + " 启用后再运行。");
        }
        return prepared;
    }

    /** 路由只看亲手提交的命令；@path 展开内容只进入模型上下文，不成为策略授权。 */
    static ExpandedInput expand(SubmittedInput submitted, ExpandedInput delivered) {
        Prepared prepared = parse(submitted.text());
        if (!prepared.runnable()) throw new IllegalArgumentException("工作流帮助或错误不能作为任务执行");
        Workflow workflow = prepared.workflow();
        return ExpandedInput.of(PromptRepository.renderBuiltinRequired("injections/workflow-command.md", Map.of(
                "skill", workflow.skill(),
                "action", workflow.action(),
                "description", workflow.description(),
                "references", String.join("\n", workflow.references().stream().map(path -> "- " + path).toList()),
                "request", delivered.text())));
    }

    static List<SlashCommandCatalog.SlashCommandHint> slashCommandHints() {
        List<SlashCommandCatalog.SlashCommandHint> hints = new ArrayList<>();
        hints.add(new SlashCommandCatalog.SlashCommandHint("/openspec", "/openspec", "查看 OpenSpec 工作流命令"));
        hints.add(new SlashCommandCatalog.SlashCommandHint("/superpowers", "/superpowers", "查看 Superpowers 工作流命令"));
        for (Workflow workflow : WORKFLOWS) {
            String command = "/" + workflow.skill() + " " + workflow.action();
            hints.add(new SlashCommandCatalog.SlashCommandHint(command + " ", command + " [任务或变更]", workflow.description()));
            String alias = (workflow.skill().equals("openspec") ? "/opsx:" : "/superpowers:") + workflow.action();
            hints.add(new SlashCommandCatalog.SlashCommandHint(alias + " ", alias + " [任务或变更]", workflow.description()));
        }
        hints.add(new SlashCommandCatalog.SlashCommandHint("/superpowers:write-plan ",
                "/superpowers:write-plan [任务]", "编写实施计划"));
        hints.add(new SlashCommandCatalog.SlashCommandHint("/superpowers:execute-plan ",
                "/superpowers:execute-plan [任务]", "按计划顺序实施"));
        return List.copyOf(hints);
    }

    private static String help(String skill) {
        StringBuilder result = new StringBuilder(skill.equals("openspec") ? "OpenSpec 工作流\n" : "Superpowers 工作流\n");
        for (Workflow workflow : WORKFLOWS) {
            if (workflow.skill().equals(skill)) {
                result.append("  /").append(skill).append(' ').append(workflow.action())
                        .append(" [任务或变更] — ").append(workflow.description()).append('\n');
            }
        }
        if (skill.equals("openspec")) result.append("也支持 /opsx:propose、/opsx:apply 等同名阶段别名。\n");
        else result.append("也支持 /superpowers:brainstorm、/superpowers:write-plan、/superpowers:execute-plan 等别名。\n");
        return result.append("未指定任务时结合当前对话选择目标；需要补充时会询问。\n")
                .append("/skill show ").append(skill).append(" 查看指引；/skill on/off ").append(skill).append(" 切换启用状态。")
                .toString();
    }

    private static Workflow openspec(String action, String description, String file) {
        return new Workflow("openspec", action, description, List.of("references/openspec-" + file + ".md"));
    }

    private static Workflow superpowers(String action, String description, String directory) {
        return new Workflow("superpowers", action, description, List.of("references/" + directory + "/SKILL.md"));
    }

    private static boolean isHelp(String value) {
        return value.equalsIgnoreCase("help") || value.equals("--help") || value.equals("-h");
    }

    private static String[] split(String value) {
        String[] parts = (value == null ? "" : value.trim()).split("\\s+", 2);
        return new String[]{parts[0], parts.length > 1 ? parts[1] : ""};
    }
}

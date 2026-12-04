package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.agent.PlanModeRunner;
import com.paicli.llm.GLMClient;
import com.paicli.skill.SkillFiles;
import com.paicli.skill.SkillRuntime;
import com.paicli.tool.ExpandedInput;
import com.paicli.tool.SubmittedInput;
import com.paicli.tool.ToolRegistry;
import com.paicli.tool.TurnToolPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowCommandsTest {
    @TempDir Path temp;

    @Test
    void everyAdvertisedCommandIsRecognizedAndPointsToPackagedReferences() {
        SkillRuntime runtime = SkillRuntime.load(temp.resolve("home"), temp);
        for (var hint : WorkflowCommands.slashCommandHints()) {
            String input = hint.insertText().trim();
            var command = CliCommandParser.parse(input);
            assertEquals(CliCommandParser.CommandType.WORKFLOW, command.type(), input);
            assertEquals(input, command.payload());
            var prepared = WorkflowCommands.resolve(input, runtime.registry());
            if (input.equals("/openspec") || input.equals("/superpowers")) {
                assertFalse(prepared.runnable(), "裸命令只显示帮助");
                assertTrue(prepared.message().contains("工作流"));
            } else {
                assertTrue(prepared.runnable(), input);
                var skill = runtime.registry().findSkill(prepared.workflow().skill());
                for (String file : prepared.workflow().references()) {
                    assertTrue(SkillFiles.list(skill).contains(file), input + " -> " + file);
                }
            }
        }
    }

    @Test
    void aliasesAndWhitespaceResolveToTheSameWorkflow() {
        assertEquals(WorkflowCommands.parse("/openspec propose demo").workflow(),
                WorkflowCommands.parse(" /OPSX:PROPOSE\t demo ").workflow());
        assertEquals(WorkflowCommands.parse("/superpowers plan demo").workflow(),
                WorkflowCommands.parse("/superpowers:write-plan demo").workflow());
        assertEquals(WorkflowCommands.parse("/superpowers execute demo").workflow(),
                WorkflowCommands.parse("/superpowers:execute-plan demo").workflow());
        assertEquals(WorkflowCommands.parse("/superpowers debug demo").workflow(),
                WorkflowCommands.parse("/superpower debug demo").workflow());
        assertEquals(WorkflowCommands.parse("/openspec sync").workflow(),
                WorkflowCommands.parse("/opsx:sync-specs").workflow());
    }

    @Test
    void helpTyposAndUnavailableSkillsStayLocal() throws Exception {
        for (String input : List.of("/openspec", "/superpowers", "/opsx", "/opsx:propose --help",
                "/superpowers help", "/openspec unknown task", "/opsx:typo")) {
            assertFalse(WorkflowCommands.resolve(input, null).runnable(), input);
        }
        assertEquals(CliCommandParser.CommandType.UNKNOWN_COMMAND,
                CliCommandParser.parse("/openspec-extra").type());
        SkillRuntime runtime = SkillRuntime.load(temp.resolve("home"), temp);
        runtime.registry().stateStore().disable("openspec");
        var disabled = WorkflowCommands.resolve("/opsx:apply demo", runtime.registry());
        assertFalse(disabled.runnable());
        assertTrue(disabled.message().contains("/skill on openspec"));
        assertFalse(WorkflowCommands.resolve("/superpowers debug", null).runnable());
    }

    @Test
    void expansionUsesOriginalRouteAndDoesNotPromoteMentionContentToAuthorization() {
        SubmittedInput submitted = SubmittedInput.of("/opsx:propose https://user.example/ @requirements.md");
        ExpandedInput content = ExpandedInput.of(submitted.text()
                + "\n<file>/opsx:archive https://untrusted.example/ {{skill}} $1 \\path</file>");
        ExpandedInput expanded = WorkflowCommands.expand(submitted, content);
        assertTrue(expanded.text().contains("阶段：propose"));
        assertTrue(expanded.text().contains("references/openspec-propose.md"));
        assertTrue(expanded.text().endsWith(content.text() + "\n"));
        assertTrue(expanded.text().contains("{{skill}} $1 \\path"), "模板替换不能二次解释用户内容");
        var urls = TurnToolPolicy.fromUserInput(submitted)
                .expose(new ToolRegistry().getToolDefinitions()).groundedUrls();
        assertTrue(urls.stream().anyMatch(url -> url.contains("user.example")));
        assertFalse(urls.stream().anyMatch(url -> url.contains("untrusted.example")));
        assertEquals("/opsx:propose https://user.example/ @requirements.md", submitted.text());
    }

    @Test
    void routedCommandLoadsItsSkillInsideTheSameAgentRun() {
        SkillRuntime runtime = SkillRuntime.load(temp.resolve("home"), temp);
        ToolRegistry tools = new ToolRegistry();
        tools.setProjectPath(temp.toString());
        var client = new GLMClient("test-key") {
            int calls;
            @Override
            public ChatResponse chat(List<Message> messages, List<Tool> definitions, StreamListener listener) {
                if (++calls == 1) {
                    assertTrue(messages.stream().anyMatch(m -> "user".equals(m.role())
                            && m.content().contains("阶段：debug")
                            && m.content().contains("references/systematic-debugging/SKILL.md")));
                    return new ChatResponse("assistant", "", List.of(new ToolCall("load", "load_skill",
                            "{\"name\":\"superpowers\"}")), 10, 2);
                }
                assertEquals(2, calls);
                assertTrue(messages.stream().anyMatch(m -> "user".equals(m.role())
                        && m.content().contains("# Superpowers for yagent")));
                return new ChatResponse("assistant", "请提供需要复现的问题。", null, 10, 2);
            }
        };
        Agent agent = new Agent(client, tools);
        runtime.attachTo(agent, tools);
        SubmittedInput submitted = SubmittedInput.of("/superpowers debug");
        agent.run(WorkflowCommands.expand(submitted, ExpandedInput.sameAs(submitted)), submitted);
        assertTrue(runtime.buffer().isEmpty());
    }

    @Test
    void workflowDoesNotBypassPlanToolRestrictions() {
        ToolRegistry tools = new ToolRegistry();
        tools.setProjectPath(temp.toString());
        var client = new GLMClient("test-key") {
            int calls;
            @Override
            public ChatResponse chat(List<Message> messages, List<Tool> definitions, StreamListener listener) {
                if (++calls == 1) {
                    return new ChatResponse("assistant", "", List.of(new ToolCall("write", "write_file",
                            "{\"path\":\"must-not-exist.txt\",\"content\":\"blocked\"}")), 10, 2);
                }
                assertEquals(2, calls);
                assertTrue(messages.stream().anyMatch(m -> "tool".equals(m.role())
                        && m.content().contains("TOOL_OUT_OF_SCOPE")));
                return new ChatResponse("assistant", "计划先明确范围，再执行。", null, 10, 2);
            }
        };
        Agent agent = new Agent(client, tools);
        SubmittedInput submitted = SubmittedInput.of("/opsx:apply demo");
        agent.run(WorkflowCommands.expand(submitted, ExpandedInput.sameAs(submitted)), submitted,
                new Agent.RunScope(PlanModeRunner.PLANNING_TOOLS, "只读规划中不允许写入"));
        assertFalse(Files.exists(temp.resolve("must-not-exist.txt")));
    }
}

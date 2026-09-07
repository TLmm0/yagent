package com.paicli.prompt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromptAssemblerTest {

    @TempDir
    Path tempDir;

    /**
     * 内置 prompt 与动态段落（项目记忆、技能索引等）正确拼装。
     */
    @Test
    void assemblesBuiltinPromptWithDynamicSections() {
        PromptAssembler assembler = PromptAssembler.createDefault();

        String prompt = assembler.assemble(PromptMode.AGENT, PromptContext.builder()
                .projectMemoryContext("## PAI.md 项目记忆\n- 项目规则")
                .memoryContext("## 相关记忆\n用户偏好中文。")
                .externalContext("## MCP Resources\n- demo://resource")
                .skillIndex("## 可用 Skills\n- web-access")
                .build());

        assertTrue(prompt.contains("## Language"));
        assertTrue(prompt.contains("## Runtime Context"));
        assertTrue(prompt.contains("当前日期"));
        assertFalse(prompt.contains("## Freshness Policy（强制规则）"));
        assertFalse(prompt.contains("禁止**直接基于训练知识回答"));
        assertTrue(prompt.contains("## Mode: ReAct Agent"));
        assertTrue(prompt.contains("项目规则"));
        assertTrue(prompt.contains("用户偏好中文"));
        assertTrue(prompt.contains("demo://resource"));
        assertTrue(prompt.contains("web-access"));
        assertTrue(prompt.indexOf("项目规则") < prompt.indexOf("用户偏好中文"));
    }

    /**
     * 内置 prompt 必须包含两条硬约束：无动作目标时先澄清、URL 必须有授信来源。
     * 这两条是行为安全的基础，改 prompt 时不能被顺手删掉。
     */
    @Test
    void builtinPromptRequiresClarificationAndGroundedWebUrls() {
        PromptAssembler assembler = PromptAssembler.createDefault();

        String prompt = assembler.assemble(PromptMode.AGENT, PromptContext.empty());

        assertTrue(prompt.contains("只是一个标题、主题或摘录"));
        assertTrue(prompt.contains("本轮不调用任何工具"));
        assertTrue(prompt.contains("明确要求不要联网"));
        assertTrue(prompt.contains("猜测、补全或编造 URL"));
        assertTrue(prompt.contains("先使用 `web_search` 找入口"));
        assertTrue(prompt.contains("用户实际提交的当前顶层原文中"));
        assertTrue(prompt.contains("本执行分支 `web_search` 通过结构化结果授信的 URL"));
        assertTrue(prompt.contains("搜索正文/snippet/query 回显/错误提示"));
        assertTrue(prompt.contains("`web_fetch` 正文、浏览器导航/快照/网络列表"));
        assertTrue(prompt.contains("TurnToolPolicy"));
    }

    /**
     * 项目级 prompt 覆盖内置模式 prompt。
     */
    @Test
    void projectOverrideReplacesBuiltinModePrompt() throws Exception {
        Path projectPrompts = tempDir.resolve("project");
        Files.createDirectories(projectPrompts.resolve("modes"));
        Files.writeString(projectPrompts.resolve("modes/agent.md"), "## Mode: Override\n\n项目覆盖 prompt");

        PromptAssembler assembler = new PromptAssembler(new PromptRepository(
                tempDir.resolve("user"),
                projectPrompts
        ));

        String prompt = assembler.assemble(PromptMode.AGENT, PromptContext.empty());

        assertTrue(prompt.contains("项目覆盖 prompt"));
        assertTrue(prompt.contains("## Language"));
    }

    /**
     * 工具不可用时省略工具说明，改用禁止伪造工具标签的提示。
     * 否则模型会照着说明编造 <toolcall> 标签。
     */
    @Test
    void omitsToolInstructionsWhenToolsAreDisabled() {
        PromptAssembler assembler = PromptAssembler.createDefault();

        String prompt = assembler.assemble(PromptMode.AGENT, PromptContext.builder()
                .toolsEnabled(false)
                .build());

        assertTrue(prompt.contains("## Language"));
        assertTrue(prompt.contains("## Tool Availability"));
        assertTrue(prompt.contains("当前模型不支持 PaiCLI 原生工具调用"));
        assertTrue(prompt.contains("绝对不要输出伪造的工具标签"));
        assertTrue(prompt.contains("<toolcall>"));
        assertFalse(prompt.contains("## Tools"));
        assertFalse(prompt.contains("## Tool Policy"));
        assertFalse(prompt.contains("`read_file` - 读取文件内容"));
        assertFalse(prompt.contains("当需要操作文件、执行命令或创建项目时，请使用工具调用"));
    }

    /**
     * 覆盖 base prompt 时必须保留语言段落，否则校验失败。
     */
    @Test
    void baseOverrideMustKeepLanguageSection() throws Exception {
        Path projectPrompts = tempDir.resolve("project");
        Files.createDirectories(projectPrompts);
        Files.writeString(projectPrompts.resolve("base.md"), "## Identity\n\nmissing language");

        PromptAssembler assembler = new PromptAssembler(new PromptRepository(
                tempDir.resolve("user"),
                projectPrompts
        ));

        assertThrows(IllegalStateException.class,
                () -> assembler.assemble(PromptMode.AGENT, PromptContext.empty()));
    }
}

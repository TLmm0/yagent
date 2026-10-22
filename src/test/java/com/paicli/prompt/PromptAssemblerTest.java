package com.paicli.prompt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        assertTrue(prompt.contains("当前模型不支持 yagent 原生工具调用"));
        assertTrue(prompt.contains("绝对不要输出伪造的工具标签"));
        assertTrue(prompt.contains("<toolcall>"));
        assertFalse(prompt.contains("## Tools"));
        assertFalse(prompt.contains("## Tool Policy"));
        assertFalse(prompt.contains("`read_file` - 读取文件内容"));
        assertFalse(prompt.contains("当需要操作文件、执行命令或创建项目时，请使用工具调用"));
    }

    /**
     * 编码 Agent 的工作方式：先读再改、照现有写法、只做要求的事、改完验证、git 克制。
     * 以前提示词里大部分篇幅在讲联网规则，这些反而一条没有。
     */
    @Test
    void agentPromptCarriesTheCodingWorkflow() {
        String prompt = PromptAssembler.createDefault().assemble(PromptMode.AGENT, PromptContext.empty());

        assertTrue(prompt.contains("## Working Style"));
        // 只有「小事自己定」时，模型把替用户编新闻正文也当成小事（2026-10-19 评测 w2c-ask-news-content）
        assertTrue(prompt.contains("缺的是事实就先问"));
        assertTrue(prompt.contains("改完要验证"));
        assertTrue(prompt.contains("没跑过的验证不能写成跑过"));
        assertTrue(prompt.contains("用户没要求时不提交、不推送"));
        assertTrue(prompt.contains("`git reset --hard`"));
        assertTrue(prompt.contains("## Response Style"));
        assertTrue(prompt.contains("`路径:行号`"));
    }

    /**
     * 工具清单不再写在提示词里：工具定义随每次请求单独发给模型，再列一遍是重复，而且会过时
     * （删之前就漏了 load_skill 和浏览器工具）。
     */
    @Test
    void promptNoLongerDuplicatesTheToolList() {
        String prompt = PromptAssembler.createDefault().assemble(PromptMode.AGENT, PromptContext.empty());

        assertFalse(prompt.contains("## Tools\n"), prompt);
        assertFalse(prompt.contains("`read_file` - 读取文件内容"));
        assertTrue(prompt.contains("## Tool Policy"), "工具使用规则要保留");
    }

    /** 没有工具时「改完要验证」这类说法无从做起，去掉；回复格式照样适用，保留。 */
    @Test
    void workingStyleIsDroppedWhenToolsAreDisabled() {
        String prompt = PromptAssembler.createDefault().assemble(PromptMode.AGENT, PromptContext.builder()
                .toolsEnabled(false)
                .build());

        assertFalse(prompt.contains("## Working Style"));
        assertFalse(prompt.contains("改完要验证"));
        assertTrue(prompt.contains("## Response Style"));
        assertTrue(prompt.contains("## Role"), "Working Style 后面的段落不能被一起删掉");
    }

    @Test
    void environmentContextGoesIntoRuntimeContext() {
        String prompt = PromptAssembler.createDefault().assemble(PromptMode.AGENT, PromptContext.builder()
                .environmentContext("- 操作系统: macOS 26.0 (aarch64)\n- 当前模型: glm / glm-5.3")
                .build());

        int runtime = prompt.indexOf("## Runtime Context");
        int nextSection = prompt.indexOf("\n## ", runtime + 1);
        String section = prompt.substring(runtime, nextSection < 0 ? prompt.length() : nextSection);
        assertTrue(section.contains("当前日期"), section);
        assertTrue(section.contains("- 操作系统: macOS 26.0 (aarch64)"), section);
        assertTrue(section.contains("- 当前模型: glm / glm-5.3"), section);
    }

    @Test
    void stripSectionRemovesOnlyTheNamedSection() {
        String text = "## A\na\n\n## Working Style\nw1\nw2\n\n## B\nb";

        assertEquals("## A\na\n\n## B\nb", PromptAssembler.stripSection(text, "Working Style"));
        assertEquals("## A\na", PromptAssembler.stripSection("## A\na\n\n## Working Style\nw", "Working Style"));
        assertEquals(text, PromptAssembler.stripSection(text, "Missing"));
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

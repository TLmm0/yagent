package com.paicli.skill;

import com.paicli.tool.ToolRegistry;
import com.paicli.wechat.WechatPolicyConfig;
import com.paicli.wechat.WechatPolicyDecider;
import com.paicli.wechat.WechatToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowSkillsTest {
    @TempDir Path temp;

    /** 真实资源全量对照解压结果：新增 reference 忘了进清单、超预算都会暴露。 */
    @ParameterizedTest
    @ValueSource(strings = {"openspec", "superpowers"})
    void packagedWorkflowsAreDiscoverableAndReadableWithoutTruncation(String name) throws Exception {
        SkillRuntime runtime = SkillRuntime.load(temp.resolve("home"), temp.resolve("project"));
        Skill skill = runtime.registry().findSkill(name);
        assertNotNull(skill, name + " 必须随 jar 交付");
        assertEquals(Skill.Source.BUILTIN, skill.source());
        assertTrue(skill.body().length() <= 5 * 1024, "适配说明不能被正文预算截断");
        assertTrue(SkillFiles.list(skill).size() <= SkillFiles.MAX_LISTED_FILES);

        Path packaged = Path.of(getClass().getResource("/skills/" + name).toURI());
        try (var files = Files.walk(packaged)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String relative = packaged.relativize(file).toString().replace('\\', '/');
                Path extracted = skill.skillMdPath().getParent().resolve(relative);
                assertTrue(Files.isRegularFile(extracted), "漏解压: " + relative);
                assertEquals(Files.readString(file), Files.readString(extracted), relative);
                assertTrue(Files.readString(file).length() <= SkillFiles.MAX_FILE_CHARS, relative);
                String result = SkillFiles.read(skill, relative);
                assertFalse(result.contains("load_skill 失败"), result);
                assertFalse(result.contains("后面部分已截断"), relative);
            }
        }

        ToolRegistry tools = new ToolRegistry();
        tools.setSkillRegistry(runtime.registry());
        tools.setSkillContextBuffer(runtime.buffer());
        String result = tools.executeTool("load_skill", "{\"name\":\"" + name + "\"}");
        assertTrue(result.contains("已加载 skill"), result);
        String injected = runtime.buffer().drain();
        assertTrue(injected.contains(skill.body().trim()));
        assertTrue(injected.contains("references/"));
        assertFalse(injected.contains("skill body truncated"));
        assertTrue(SkillIndexFormatter.format(runtime.registry().enabledSkills()).contains("**" + name + "**"));
    }

    @Test
    void projectOverridesAndBuffersStayIsolatedBetweenWorkspaces() throws Exception {
        Path home = temp.resolve("home");
        Path firstProject = temp.resolve("one");
        Path secondProject = temp.resolve("two");
        writeSkill(home.resolve(".paicli/skills/openspec"), "openspec", "user version");
        writeSkill(firstProject.resolve(".paicli/skills/openspec"), "openspec", "project version");
        SkillRuntime first = SkillRuntime.load(home, firstProject);
        SkillRuntime second = SkillRuntime.load(home, secondProject);
        assertEquals("project version", first.registry().findSkill("openspec").body().trim());
        assertEquals("user version", second.registry().findSkill("openspec").body().trim());
        first.buffer().push("openspec", "first session only");
        assertTrue(second.buffer().isEmpty());

        first.registry().stateStore().disable("superpowers");
        assertNull(SkillRuntime.load(home, secondProject).registry().findSkill("superpowers"));
    }

    @Test
    void extractionFailureStillLoadsProjectSkillsAndReportsWarning() throws Exception {
        Path home = temp.resolve("home");
        Files.createDirectories(home.resolve(".paicli"));
        Files.writeString(home.resolve(".paicli/skills-cache"), "blocked by a file");
        Path project = temp.resolve("project");
        writeSkill(project.resolve(".paicli/skills/custom"), "custom", "usable");
        var warnings = new ArrayList<String>();
        SkillRuntime runtime = SkillRuntime.load(home, project, warnings::add);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("内置 skill 解压失败"));
        assertNotNull(runtime.registry().findSkill("custom"));
    }

    @Test
    void wechatCanReadWorkflowReferencesButCannotRunUnlistedCommandsOrEscapeSkill() {
        SkillRuntime runtime = SkillRuntime.load(temp.resolve("home"), temp.resolve("project"));
        WechatToolRegistry tools = new WechatToolRegistry(
                new WechatPolicyDecider(WechatPolicyConfig.forWorkspace(temp.resolve("project"))));
        tools.setSkillRegistry(runtime.registry());
        tools.setSkillContextBuffer(runtime.buffer());
        String guide = tools.executeToolOutput("load_skill", "{\"name\":\"superpowers\"}").text();
        assertTrue(guide.contains("已加载 skill"), guide);
        String reference = tools.executeToolOutput("load_skill",
                "{\"name\":\"superpowers\",\"file\":\"references/test-driven-development/SKILL.md\"}").text();
        assertTrue(reference.contains("Test-Driven Development"), reference);
        String escape = tools.executeToolOutput("load_skill",
                "{\"name\":\"superpowers\",\"file\":\"../openspec/SKILL.md\"}").text();
        assertTrue(escape.contains("只能读 skill"), escape);
        String command = tools.executeToolOutput("execute_command",
                "{\"command\":\"openspec list --json\"}").text();
        assertTrue(command.contains("微信通道策略拒绝"), command);
    }

    private static void writeSkill(Path directory, String name, String body) throws Exception {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("SKILL.md"),
                "---\nname: " + name + "\ndescription: test\n---\n" + body + "\n");
    }
}

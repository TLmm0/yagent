package com.paicli.skill;

import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class LoadSkillToolTest {

    /**
     * 加载已存在的 skill 正文进缓冲区。
     */
    @Test
    void loadsExistingSkillIntoBuffer(@TempDir Path tempDir) throws IOException {
        SkillRegistry registry = registryWith(tempDir, "web-access", "决策手册",
                "# Body\nwhen to fetch\nwhen to browse\n");
        SkillContextBuffer buffer = new SkillContextBuffer();
        ToolRegistry tools = new ToolRegistry();
        tools.setSkillRegistry(registry);
        tools.setSkillContextBuffer(buffer);

        String result = tools.executeTool("load_skill", "{\"name\":\"web-access\"}");

        assertTrue(result.contains("已加载 skill 'web-access'"), result);
        assertFalse(buffer.isEmpty());
        String drained = buffer.drain();
        assertTrue(drained.contains("when to fetch"));
        assertTrue(drained.contains("已加载 Skill：web-access"));
    }

    /**
     * 未知 skill 名报错。
     */
    @Test
    void failsForUnknownSkill(@TempDir Path tempDir) throws IOException {
        SkillRegistry registry = registryWith(tempDir, "real-one", "desc", "body");
        SkillContextBuffer buffer = new SkillContextBuffer();
        ToolRegistry tools = new ToolRegistry();
        tools.setSkillRegistry(registry);
        tools.setSkillContextBuffer(buffer);

        String result = tools.executeTool("load_skill", "{\"name\":\"nonexistent\"}");
        assertTrue(result.contains("未找到"), result);
        assertTrue(buffer.isEmpty());
    }

    /**
     * 已禁用的 skill 拒绝加载。
     */
    @Test
    void failsForDisabledSkill(@TempDir Path tempDir) throws IOException {
        Path stateFile = tempDir.resolve("skills.json");
        SkillStateStore state = new SkillStateStore(stateFile);
        state.disable("web-access");

        SkillRegistry registry = new SkillRegistry(null,
                writeUserSkill(tempDir, "web-access", "desc", "body").getParent().getParent(),
                null, state);
        registry.reload();

        SkillContextBuffer buffer = new SkillContextBuffer();
        ToolRegistry tools = new ToolRegistry();
        tools.setSkillRegistry(registry);
        tools.setSkillContextBuffer(buffer);

        String result = tools.executeTool("load_skill", "{\"name\":\"web-access\"}");
        assertTrue(result.contains("已被禁用"), result);
        assertTrue(buffer.isEmpty());
    }

    /**
     * 超长正文截断。
     * skill 正文没有上限的话，一个大文件就能占满上下文。
     */
    @Test
    void truncatesOversizedBody(@TempDir Path tempDir) throws IOException {
        StringBuilder big = new StringBuilder();
        while (big.length() < 6 * 1024) big.append("0123456789");
        SkillRegistry registry = registryWith(tempDir, "huge", "desc", big.toString());

        SkillContextBuffer buffer = new SkillContextBuffer();
        ToolRegistry tools = new ToolRegistry();
        tools.setSkillRegistry(registry);
        tools.setSkillContextBuffer(buffer);

        String result = tools.executeTool("load_skill", "{\"name\":\"huge\"}");
        assertTrue(result.contains("已加载 skill 'huge'"));

        String drained = buffer.drain();
        assertTrue(drained.contains("(skill body truncated"), "应包含截断标记");
    }

    /**
     * 缺 name 参数时报错。
     */
    @Test
    void failsWhenNameMissing() {
        ToolRegistry tools = new ToolRegistry();
        tools.setSkillRegistry(new SkillRegistry(null, null, null, null));
        tools.setSkillContextBuffer(new SkillContextBuffer());

        String result = tools.executeTool("load_skill", "{}");
        assertTrue(result.contains("name 不能为空"), result);
    }

    private static SkillRegistry registryWith(Path tempDir, String name, String desc, String body) throws IOException {
        Path userRoot = writeUserSkill(tempDir, name, desc, body).getParent().getParent();
        SkillStateStore state = new SkillStateStore(tempDir.resolve("skills.json"));
        SkillRegistry registry = new SkillRegistry(null, userRoot, null, state);
        registry.reload();
        return registry;
    }

    private static Path writeUserSkill(Path tempDir, String name, String desc, String body) throws IOException {
        Path userRoot = tempDir.resolve("user-skills");
        Path skillDir = userRoot.resolve(name);
        Files.createDirectories(skillDir);
        Path skillMd = skillDir.resolve("SKILL.md");
        Files.writeString(skillMd,
                "---\nname: " + name
                        + "\ndescription: " + desc
                        + "\n---\n" + body + "\n");
        return skillMd;
    }
}

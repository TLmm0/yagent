package com.paicli.skill;

import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 渐进加载第三层：skill 附带的文件用 load_skill(name, file) 按需读。
 *
 * <p>以前 SKILL.md 叫模型 ls 之后 read_file，而 read_file 被 PathGuard 限定在项目根，
 * skill 目录在 ~/.paicli 下，照做必然被拒。</p>
 */
class SkillFilesTest {

    @Test
    void bodyEndsWithTheListOfBundledFiles(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);

        fixture.tools.executeTool("load_skill", "{\"name\":\"web-access\"}");
        String injected = fixture.buffer.drain();

        assertTrue(injected.contains("- references/cdp-cheatsheet.md"), injected);
        assertTrue(injected.contains("- references/site-patterns/x.com.md"), injected);
        assertTrue(injected.contains("file=\"<下面的路径>\""), injected);
        assertFalse(injected.contains("- SKILL.md"), "SKILL.md 本身已经在正文里，不该再列");
        assertFalse(injected.contains(".version"), "隐藏文件不列");
    }

    @Test
    void skillWithoutBundledFilesGetsNoList(@TempDir Path tempDir) throws IOException {
        Path skillDir = writeSkill(tempDir, "plain");
        ToolRegistry tools = new ToolRegistry();
        SkillContextBuffer buffer = new SkillContextBuffer();
        tools.setSkillRegistry(registry(tempDir));
        tools.setSkillContextBuffer(buffer);

        tools.executeTool("load_skill", "{\"name\":\"plain\"}");

        assertTrue(Files.isDirectory(skillDir));
        assertFalse(buffer.drain().contains("本 skill 附带的文件"));
    }

    /** 附带文件直接作为工具结果返回，不进注入缓冲：它是参考资料，当轮就要用。 */
    @Test
    void readsABundledFileDirectly(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);

        String result = fixture.tools.executeTool("load_skill",
                "{\"name\":\"web-access\",\"file\":\"references/site-patterns/x.com.md\"}");

        assertTrue(result.contains("📄 web-access/references/site-patterns/x.com.md"), result);
        assertTrue(result.contains("x.com 的已知陷阱"), result);
        assertTrue(fixture.buffer.isEmpty(), "读附带文件不该往注入缓冲里塞东西");
    }

    @Test
    void acceptsDotSlashAndBackslashSeparators(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);

        String dotSlash = fixture.tools.executeTool("load_skill",
                "{\"name\":\"web-access\",\"file\":\"./references/cdp-cheatsheet.md\"}");
        String backslash = fixture.tools.executeTool("load_skill",
                "{\"name\":\"web-access\",\"file\":\"references\\\\cdp-cheatsheet.md\"}");

        assertTrue(dotSlash.contains("navigate_page"), dotSlash);
        assertTrue(backslash.contains("navigate_page"), backslash);
    }

    @Test
    void directoryReturnsItsFileList(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);

        String result = fixture.tools.executeTool("load_skill",
                "{\"name\":\"web-access\",\"file\":\"references/site-patterns\"}");

        assertTrue(result.contains("- references/site-patterns/x.com.md"), result);
        assertFalse(result.contains("cdp-cheatsheet"), "只列这个目录下的: " + result);
    }

    @Test
    void missingFileListsWhatIsAvailable(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);

        String result = fixture.tools.executeTool("load_skill",
                "{\"name\":\"web-access\",\"file\":\"references/site-patterns/weibo.com.md\"}");

        assertTrue(result.contains("里没有 references/site-patterns/weibo.com.md"), result);
        assertTrue(result.contains("references/site-patterns/x.com.md"), result);
    }

    @Test
    void refusesPathsOutsideTheSkillDirectory(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);
        writeSkill(tempDir, "other");
        Path secret = tempDir.resolve("secret.txt");
        Files.writeString(secret, "TOP SECRET");

        for (String path : List.of(
                "../other/SKILL.md",
                "references/../../other/SKILL.md",
                secret.toString(),
                "~/.ssh/id_rsa")) {
            String result = fixture.tools.executeTool("load_skill",
                    "{\"name\":\"web-access\",\"file\":\"" + path.replace("\\", "\\\\") + "\"}");
            assertTrue(result.contains("只能读 skill 'web-access' 自己目录里的文件"), path + " -> " + result);
            assertFalse(result.contains("TOP SECRET"), path);
        }
    }

    /** skill 目录里放一个指向外面的软链：路径看着在目录里，真实位置在外面，必须按真实路径拒绝。 */
    @Test
    void refusesSymlinksThatPointOutside(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);
        Path secret = tempDir.resolve("secret.txt");
        Files.writeString(secret, "TOP SECRET");
        Path link = fixture.skillDir.resolve("references/leak.md");
        try {
            Files.createSymbolicLink(link, secret);
        } catch (UnsupportedOperationException | IOException e) {
            return; // 不支持软链的文件系统上没有这个风险
        }

        String result = fixture.tools.executeTool("load_skill",
                "{\"name\":\"web-access\",\"file\":\"references/leak.md\"}");

        assertTrue(result.contains("只能读 skill 'web-access' 自己目录里的文件"), result);
        assertFalse(result.contains("TOP SECRET"), result);
        assertFalse(SkillFiles.list(fixture.registry.findSkill("web-access")).contains("references/leak.md"),
                "指向外面的软链不该出现在清单里");
    }

    @Test
    void truncatesOversizedFiles(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);
        Files.writeString(fixture.skillDir.resolve("references/huge.md"),
                "x".repeat(SkillFiles.MAX_FILE_CHARS + 500));

        String result = fixture.tools.executeTool("load_skill",
                "{\"name\":\"web-access\",\"file\":\"references/huge.md\"}");

        assertTrue(result.contains("后面部分已截断"), result.substring(0, 200));
        assertTrue(result.length() < SkillFiles.MAX_FILE_CHARS + 300);
    }

    @Test
    void disabledSkillFilesAreNotReadable(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);
        fixture.registry.stateStore().disable("web-access");

        String result = fixture.tools.executeTool("load_skill",
                "{\"name\":\"web-access\",\"file\":\"references/cdp-cheatsheet.md\"}");

        assertTrue(result.contains("已被禁用"), result);
    }

    /**
     * 内置 web-access 里写的每个 file= 路径都要真实存在，并且在解压清单里：
     * 改名或删文件时 SKILL.md 没跟着改，模型照着指引调用只会拿到「没有这个文件」。
     */
    @Test
    void everyFileTheBuiltinWebAccessSkillPointsToExists(@TempDir Path tempDir) throws IOException {
        String skillMd = resource("skills/web-access/SKILL.md");
        Matcher matcher = Pattern.compile("file=\"(references/[^\"<>]+)\"").matcher(skillMd);
        int checked = 0;
        while (matcher.find()) {
            String path = matcher.group(1);
            assertNotNull(getClass().getClassLoader().getResource("skills/web-access/" + path),
                    "SKILL.md 指向的文件不存在: " + path);
            checked++;
        }
        assertTrue(checked > 0, "SKILL.md 里应当有 file= 用法");

        new SkillBuiltinExtractor(tempDir).extractAll();
        SkillRegistry builtinRegistry = new SkillRegistry(tempDir, null, null, null);
        builtinRegistry.reload();
        Skill builtin = builtinRegistry.findSkill("web-access");
        List<String> extracted = SkillFiles.list(builtin);
        for (String site : List.of("github.com", "juejin.cn", "mp.weixin.qq.com", "x.com",
                "xiaohongshu.com", "zhuanlan.zhihu.com")) {
            assertTrue(extracted.contains("references/site-patterns/" + site + ".md"),
                    "解压后缺少 " + site + "：" + extracted);
        }
        assertTrue(extracted.contains("references/cdp-cheatsheet.md"), extracted.toString());
        assertFalse(skillMd.contains("skills-cache"), "不要再叫模型去 ls 缓存目录");
    }

    private record Fixture(ToolRegistry tools, SkillContextBuffer buffer, SkillRegistry registry, Path skillDir) {
    }

    private static Fixture fixture(Path tempDir) throws IOException {
        Path skillDir = writeSkill(tempDir, "web-access");
        Files.createDirectories(skillDir.resolve("references/site-patterns"));
        Files.writeString(skillDir.resolve("references/cdp-cheatsheet.md"), "navigate_page → take_snapshot\n");
        Files.writeString(skillDir.resolve("references/site-patterns/x.com.md"), "# x.com 的已知陷阱\n需要登录\n");
        Files.writeString(skillDir.resolve(".version"), "1.3.0");
        SkillRegistry registry = registry(tempDir);
        ToolRegistry tools = new ToolRegistry();
        SkillContextBuffer buffer = new SkillContextBuffer();
        tools.setSkillRegistry(registry);
        tools.setSkillContextBuffer(buffer);
        return new Fixture(tools, buffer, registry, skillDir);
    }

    private static Path writeSkill(Path tempDir, String name) throws IOException {
        Path skillDir = tempDir.resolve("user-skills").resolve(name);
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"),
                "---\nname: " + name + "\ndescription: test\n---\n# " + name + " body\n");
        return skillDir;
    }

    private static SkillRegistry registry(Path tempDir) {
        SkillRegistry registry = new SkillRegistry(null, tempDir.resolve("user-skills"), null,
                new SkillStateStore(tempDir.resolve("skills.json")));
        registry.reload();
        return registry;
    }

    private String resource(String path) throws IOException {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(path)) {
            assertNotNull(in, path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

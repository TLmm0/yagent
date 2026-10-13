package com.paicli.skill;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SkillFrontmatterParserTest {

    /**
     * 解析单行字段。
     */
    @Test
    void parsesSingleLineFields() {
        String input = """
                ---
                name: web-access
                version: "1.0.0"
                ---
                body content
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        Map<String, Object> fm = r.frontmatter();
        assertEquals("web-access", fm.get("name"));
        assertEquals("1.0.0", fm.get("version"));
        assertEquals("body content\n", r.body());
        assertTrue(r.warnings().isEmpty());
    }

    /**
     * 解析跨行的 description。
     */
    @Test
    void parsesMultilineDescription() {
        String input = """
                ---
                name: web-access
                description: |
                  第一行
                  第二行
                ---
                hello
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        Object desc = r.frontmatter().get("description");
        assertEquals("第一行 第二行", desc);
    }

    /**
     * 解析行内数组写法。
     */
    @Test
    void parsesInlineArray() {
        String input = """
                ---
                name: foo
                tags: [web, browser, fetch]
                ---
                body
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        @SuppressWarnings("unchecked")
        List<String> tags = (List<String>) r.frontmatter().get("tags");
        assertEquals(List.of("web", "browser", "fetch"), tags);
    }

    /**
     * 块状数组（YAML 标准写法）：每项一行、以短横线开头。
     */
    @Test
    void parsesBlockList() {
        String input = """
                ---
                name: foo
                tags:
                  - harness
                  - "review"
                  - workflow
                version: 0.1.0
                ---
                body
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertEquals(List.of("harness", "review", "workflow"), r.frontmatter().get("tags"));
        assertEquals("0.1.0", r.frontmatter().get("version"));
        assertTrue(r.warnings().isEmpty(), () -> "不该有警告: " + r.warnings());
    }

    /**
     * 短横线和 key 对齐、不缩进，也是合法 YAML。
     */
    @Test
    void parsesBlockListAlignedWithKey() {
        String input = """
                ---
                tags:
                - a
                - b
                name: foo
                ---
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertEquals(List.of("a", "b"), r.frontmatter().get("tags"));
        assertEquals("foo", r.frontmatter().get("name"));
        assertTrue(r.warnings().isEmpty(), () -> "不该有警告: " + r.warnings());
    }

    /**
     * 块状嵌套对象整块跳过、只报一条警告，不影响后面的字段。
     */
    @Test
    void skipsBlockNestedObjectWithSingleWarning() {
        String input = """
                ---
                metadata:
                  owner: someone
                  team: infra
                name: foo
                ---
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertEquals(1, r.warnings().size(), () -> "应只有一条警告: " + r.warnings());
        assertTrue(r.warnings().get(0).contains("metadata"));
        assertFalse(r.frontmatter().containsKey("metadata"));
        assertEquals("foo", r.frontmatter().get("name"));
    }

    /**
     * 数组里套对象（- key: value）同样不支持，整块跳过。
     */
    @Test
    void skipsListOfObjects() {
        String input = """
                ---
                hooks:
                  - event: start
                    run: echo hi
                name: foo
                ---
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertEquals(1, r.warnings().size(), () -> "应只有一条警告: " + r.warnings());
        assertFalse(r.frontmatter().containsKey("hooks"));
        assertEquals("foo", r.frontmatter().get("name"));
    }

    /**
     * key: 后面既没有值、下面也没有缩进内容，仍然报缺少值。
     */
    @Test
    void warnsOnEmptyValue() {
        String input = """
                ---
                license:
                name: foo
                ---
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("license") && w.contains("缺少值")));
        assertEquals("foo", r.frontmatter().get("name"));
    }

    /**
     * 项目自带的 skill 必须能干净解析，否则每次启动都会打警告。
     */
    @Test
    void bundledSkillsParseWithoutWarnings() throws Exception {
        for (String skill : List.of("better-harness", "web-access")) {
            String path = "/skills/" + skill + "/SKILL.md";
            try (var in = SkillFrontmatterParserTest.class.getResourceAsStream(path)) {
                assertNotNull(in, "找不到内置 skill: " + path);
                SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(
                        new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                assertTrue(r.warnings().isEmpty(), () -> skill + " 有警告: " + r.warnings());
                assertEquals(skill, r.frontmatter().get("name"));
                assertInstanceOf(List.class, r.frontmatter().get("tags"));
            }
        }
    }

    /**
     * 缺结束分隔符时给出警告而不是静默失败。
     */
    @Test
    void warnsOnMissingClosingMarker() {
        String input = """
                ---
                name: foo
                body without closing
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertFalse(r.warnings().isEmpty());
        assertTrue(r.warnings().get(0).contains("结束标记"));
    }

    /**
     * 缺起始分隔符时给出警告。
     */
    @Test
    void warnsOnMissingOpeningMarker() {
        String input = "name: foo\nbody\n";
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("起始标记")));
    }

    /**
     * 嵌套对象字段给出警告（只支持扁平结构）。
     */
    @Test
    void warnsOnNestedObjectField() {
        String input = """
                ---
                name: foo
                metadata: { nested: object }
                ---
                body
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("嵌套对象")));
        assertEquals("foo", r.frontmatter().get("name"));
    }

    /**
     * 去掉字符串值两侧的引号。
     */
    @Test
    void stripsQuotesFromStringValues() {
        String input = """
                ---
                name: "quoted-name"
                version: '0.0.1'
                ---
                """;
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertEquals("quoted-name", r.frontmatter().get("name"));
        assertEquals("0.0.1", r.frontmatter().get("version"));
    }

    /**
     * frontmatter 之后正文为空也能处理。
     */
    @Test
    void handlesEmptyBody() {
        String input = "---\nname: foo\n---\n";
        SkillFrontmatterParser.ParseResult r = SkillFrontmatterParser.parse(input);
        assertEquals("foo", r.frontmatter().get("name"));
        assertEquals("", r.body());
    }
}

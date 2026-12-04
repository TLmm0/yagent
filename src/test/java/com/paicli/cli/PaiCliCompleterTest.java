package com.paicli.cli;

import org.jline.reader.Candidate;
import org.jline.reader.ParsedLine;
import org.junit.jupiter.api.Test;
import com.paicli.mcp.resources.McpResourceDescriptor;
import com.paicli.skill.Skill;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaiCliCompleterTest {

    /**
     * 只输入 / 时每个命令只列一行，子命令不展开——全部列出来比一屏还高，看不到开头。
     * 行首敲 / 会自动弹出这份列表（LineReaderSetup.configureSlashCommandHint）。
     */
    @Test
    void bareSlashListsEachTopLevelCommandOnce() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/", "/"), candidates);

        List<String> values = candidates.stream().map(Candidate::value).toList();
        assertTrue(values.containsAll(List.of("/model", "/browser", "/compact", "/skill", "/hitl", "/exit")), values.toString());
        assertTrue(values.stream().noneMatch(v -> v.contains(" ")), values.toString());
        assertEquals(values.size(), values.stream().distinct().count(), values.toString());
        assertTrue(values.size() < SlashCommandCatalog.slashCommandHints().size());
        Candidate skill = candidates.stream().filter(c -> c.value().equals("/skill")).findFirst().orElseThrow();
        assertEquals("查看 skill 列表", skill.descr(), "有不带参数的那条时用它的说明");
    }

    /**
     * 选中顶层命令后再按 Tab，列出它的子命令。
     */
    @Test
    void tabAfterTopLevelCommandListsItsSubcommands() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/skill ", ""), candidates);

        assertTrue(candidates.stream().map(Candidate::displ).toList().containsAll(List.of("list", "on", "off")),
                candidates.stream().map(Candidate::displ).toList().toString());
    }

    @Test
    void workflowRootsAppearOnceAndNamespacedAliasesCompleteOnDemand() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();
        completer.complete(null, parsed("/", "/"), candidates);
        List<String> roots = candidates.stream().map(Candidate::value).toList();
        assertTrue(roots.containsAll(List.of("/openspec", "/superpowers")));
        assertTrue(roots.stream().noneMatch(WorkflowCommands::isNamespacedAlias));

        candidates.clear();
        completer.complete(null, parsed("/openspec pr", "pr"), candidates);
        assertEquals(List.of("propose "), candidates.stream().map(Candidate::value).toList());

        candidates.clear();
        completer.complete(null, parsed("/opsx:", "/opsx:"), candidates);
        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("/opsx:apply ")));
        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("/opsx:propose ")));

        candidates.clear();
        completer.complete(null, parsed("/superpowers ", ""), candidates);
        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("debug ")));
        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("verify ")));

        candidates.clear();
        completer.complete(null, parsed("/superpowers:write", "/superpowers:write"), candidates);
        assertEquals(List.of("/superpowers:write-plan "), candidates.stream().map(Candidate::value).toList());
    }

    /**
     * 补全子命令时不重复已输入的前缀。
     */
    @Test
    void completesSubCommandWithoutDuplicatingPrefix() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/mcp r", "r"), candidates);

        Candidate restart = candidates.stream()
                .filter(c -> c.displ().equals("/mcp restart <name>"))
                .findFirst()
                .orElseThrow();
        assertEquals("restart ", restart.value());
    }

    /**
     * 普通词不触发补全，不打扰正常输入。
     */
    @Test
    void ignoresNormalWords() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("hello", "hello"), candidates);

        assertTrue(candidates.isEmpty());
    }

    /**
     * /model 后补全 provider 名。
     */
    @Test
    void completesModelProviderNames() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/model st", "st"), candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("step")));
    }

    /**
     * /config provider 的补全。
     */
    @Test
    void completesConfigProviderCommand() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/config provider fr", "fr"), candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("freellmapi ")));
    }

    /**
     * agnes provider 的补全。
     */
    @Test
    void completesAgnesProviderCommand() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/config provider ag", "ag"), candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("agnes ")));
    }

    /**
     * xfyun provider 的补全。
     */
    @Test
    void completesXfyunProviderCommand() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/config provider xf", "xf"), candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("xfyun ")));
    }

    /**
     * 从已注册资源里补全 MCP server 名。
     * 候选来自运行时实际连上的 server，不是硬编码列表。
     */
    @Test
    void completesMcpServerNamesFromResources() {
        PaiCliCompleter completer = new PaiCliCompleter(() -> List.of(
                new McpResourceDescriptor("chrome-devtools", "file:///a", "a", "", "", "text/plain", null),
                new McpResourceDescriptor("filesystem", "file:///b", "b", "", "", "text/plain", null)
        ));
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/mcp logs ch", "ch"), candidates);

        Candidate candidate = candidates.stream()
                .filter(c -> c.value().equals("chrome-devtools"))
                .findFirst()
                .orElseThrow();
        assertEquals("MCP server", candidate.group());
    }

    /**
     * 补全 skill 名。
     */
    @Test
    void completesSkillNames() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of, () -> List.of(
                skill("web-access", "浏览器和联网策略"),
                skill("ai-article", "文章写作")
        ));
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/skill show web", "web"), candidates);

        Candidate candidate = candidates.stream()
                .filter(c -> c.value().equals("web-access"))
                .findFirst()
                .orElseThrow();
        assertEquals("浏览器和联网策略", candidate.descr());
    }

    /**
     * 补全 /skill 的子命令。
     */
    @Test
    void completesSkillSubCommands() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/skill sh", "sh"), candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("show ")));
    }

    /**
     * 补全 /task 的子命令。
     */
    @Test
    void completesTaskSubCommands() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("/task ca", "ca"), candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("cancel ")));
    }

    /**
     * 补全 @path 本地路径引用。
     */
    @Test
    void completesLocalPathMentions() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("@pom", "@pom"), candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("@pom.xml")));
    }

    /**
     * 补全 @image: 图片引用，保留 token 前缀。
     */
    @Test
    void completesImagePathMentionsWithTokenPrefix() {
        PaiCliCompleter completer = new PaiCliCompleter(List::of);
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("@image:pom", "@image:pom"), candidates);

        assertTrue(candidates.stream().anyMatch(c -> c.value().equals("@image:pom.xml")));
    }

    private static Skill skill(String name, String description) {
        return new Skill(name, description, "1.0.0", null, List.of(), Skill.Source.USER, "body", null, null);
    }

    private static ParsedLine parsed(String line, String word) {
        return new ParsedLine() {
            @Override public String word() { return word; }
            @Override public int wordCursor() { return word.length(); }
            @Override public int wordIndex() { return 0; }
            @Override public List<String> words() { return List.of(word); }
            @Override public String line() { return line; }
            @Override public int cursor() { return line.length(); }
        };
    }
}

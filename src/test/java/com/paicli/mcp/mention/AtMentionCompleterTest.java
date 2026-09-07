package com.paicli.mcp.mention;

import com.paicli.mcp.resources.McpResourceDescriptor;
import org.jline.reader.Candidate;
import org.jline.reader.ParsedLine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AtMentionCompleterTest {
    /**
     * 以 @ 开头时给出资源候选。
     */
    @Test
    void suggestsResourcesWhenWordStartsWithAt() {
        AtMentionCompleter completer = new AtMentionCompleter(() -> List.of(resource("fs", "file://README.md")));
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("@"), candidates);

        assertEquals(1, candidates.size());
        assertEquals("@fs:file://README.md", candidates.get(0).value());
    }

    /**
     * 按已输入前缀过滤候选。
     */
    @Test
    void filtersByPrefix() {
        AtMentionCompleter completer = new AtMentionCompleter(() -> List.of(
                resource("fs", "file://README.md"),
                resource("repo", "git://main")
        ));
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("@rep"), candidates);

        assertEquals(1, candidates.size());
        assertEquals("@repo:git://main", candidates.get(0).value());
    }

    /**
     * 普通词不触发补全。
     */
    @Test
    void ignoresNormalWords() {
        AtMentionCompleter completer = new AtMentionCompleter(() -> List.of(resource("fs", "file://README.md")));
        List<Candidate> candidates = new ArrayList<>();

        completer.complete(null, parsed("hello"), candidates);

        assertTrue(candidates.isEmpty());
    }

    private static McpResourceDescriptor resource(String server, String uri) {
        return new McpResourceDescriptor(server, uri, "name", "", "desc", "text/plain", null);
    }

    private static ParsedLine parsed(String word) {
        return new ParsedLine() {
            @Override public String word() { return word; }
            @Override public int wordCursor() { return word.length(); }
            @Override public int wordIndex() { return 0; }
            @Override public List<String> words() { return List.of(word); }
            @Override public String line() { return word; }
            @Override public int cursor() { return word.length(); }
        };
    }
}

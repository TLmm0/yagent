package com.paicli.tui.highlight;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CodeHighlighterTest {

    /**
     * Java 关键字、字符串、注释等语法高亮。
     */
    @Test
    void highlightsRepresentativeJavaSyntax() {
        String code = "public class Foo { public static void main(String[] args) { } }";
        String result = CodeHighlighter.highlight(code, "java");

        assertNotNull(result);
        assertTrue(result.contains("public"));
    }

    /**
     * 支持其它语言的关键字集合。
     */
    @Test
    void supportsNonJavaKeywordSets() {
        String code = "def hello():\n    print('world')\n    return True";
        String result = CodeHighlighter.highlight(code, "python");

        assertNotNull(result);
        assertTrue(result.contains("def"));
        assertTrue(result.contains("return"));
    }

    /**
     * 空输入安全，且高亮不破坏原始字符串内容。
     * 高亮只加样式，绝不能改文本本身。
     */
    @Test
    void handlesEmptyInputAndPreservesStringContent() {
        assertNull(CodeHighlighter.highlight(null, "java"));
        assertEquals("", CodeHighlighter.highlight("", "java"));

        String code = "String s = \"class\";";
        String result = CodeHighlighter.highlight(code, "java");

        assertNotNull(result);
        assertTrue(result.contains("\"class\""));
    }
}

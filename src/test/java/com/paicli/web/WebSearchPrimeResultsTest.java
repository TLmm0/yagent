package com.paicli.web;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSearchPrimeResultsTest {

    /**
     * 实际返回格式：text 是一段 JSON 字符串字面量，里面再包一个数组（2026-10-14 抓包）。
     */
    @Test
    void parsesTheDoubleEncodedArrayTheServerActuallyReturns() {
        String text = "\"[{\\\"title\\\":\\\"智谱丨BigModel 平台\\\",\\\"link\\\":\\\"https://bigmodel.cn/glm-coding\\\","
                + "\\\"content\\\":\\\"智谱 大模型开放平台\\\",\\\"media\\\":\\\"bigmodel\\\"}]\"";

        List<SearchResult> results = WebSearchPrimeResults.parse(text);

        assertEquals(1, results.size());
        assertEquals("智谱丨BigModel 平台", results.get(0).title());
        assertEquals("https://bigmodel.cn/glm-coding", results.get(0).url());
        assertEquals("智谱 大模型开放平台", results.get(0).snippet());
        assertEquals(1, results.get(0).position());
    }

    @Test
    void acceptsAPlainArrayAndSkipsItemsWithoutLink() {
        List<SearchResult> results = WebSearchPrimeResults.parse(
                "[{\"title\":\"a\",\"content\":\"no link\"},{\"title\":\"b\",\"link\":\"https://b.example\"}]");

        assertEquals(1, results.size());
        assertEquals("https://b.example", results.get(0).url());
        assertEquals(1, results.get(0).position());
    }

    /**
     * 「没搜到」和「格式不对」要分开：前者是空列表，后者是 null，调用方据此决定要不要退回别的 provider。
     */
    @Test
    void distinguishesNoResultsFromUnexpectedText() {
        assertTrue(WebSearchPrimeResults.parse("[]").isEmpty());
        assertTrue(WebSearchPrimeResults.parse("\"[]\"").isEmpty());
        assertNull(WebSearchPrimeResults.parse("MCP error -429: 额度已用完"));
        assertNull(WebSearchPrimeResults.parse("{\"error\":\"x\"}"));
        assertNull(WebSearchPrimeResults.parse(""));
        assertNull(WebSearchPrimeResults.parse(null));
    }

    @Test
    void recognisesTheToolUnderAnyServerName() {
        assertTrue(WebSearchPrimeResults.isSearchPrimeTool("mcp__zhipu_search__web_search_prime"));
        assertTrue(WebSearchPrimeResults.isSearchPrimeTool("mcp__glm__web_search_prime"));
        assertEquals(false, WebSearchPrimeResults.isSearchPrimeTool("mcp__step_search__web_search"));
    }
}

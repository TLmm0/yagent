package com.paicli.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SearchResultTest {

    /**
     * 从 URL 提取主机名作为来源标注。
     */
    @Test
    void of_extractsHostFromUrl() {
        SearchResult r = SearchResult.of(1, "开发指南", "https://docs.example.com/article/1", "示例摘要");
        assertEquals(1, r.position());
        assertEquals("docs.example.com", r.source());
        assertEquals("https://docs.example.com/article/1", r.url());
    }

    /**
     * 缺 URL 时来源留空。
     */
    @Test
    void of_keepsBlankSourceWhenUrlMissing() {
        SearchResult r = SearchResult.of(1, "纯精选摘要", "", "答案在这里");
        assertEquals("", r.source());
        assertEquals("", r.url());
    }

    /**
     * 畸形 URL 不抛异常。
     * 搜索结果来自第三方，格式不可控。
     */
    @Test
    void of_handlesMalformedUrlGracefully() {
        SearchResult r = SearchResult.of(2, "题", "not-a-url", "snippet");
        assertEquals("", r.source());
    }

    /**
     * 标题和摘要去除首尾空白。
     */
    @Test
    void of_trimsTitleAndSnippet() {
        SearchResult r = SearchResult.of(3, "  标题  ", "https://example.com", "  摘要  ");
        assertEquals("标题", r.title());
        assertEquals("摘要", r.snippet());
    }
}

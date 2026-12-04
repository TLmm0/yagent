package com.paicli.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SearchProviderFactoryTest {

    /**
     * 显式配置的 provider 优先于自动探测。
     */
    @Test
    void explicitProviderOverridesAutoDetect() {
        assertEquals("zhipu", SearchProviderFactory.pickProvider("zhipu", null, "key", "http://localhost"));
        assertEquals("searxng", SearchProviderFactory.pickProvider("searxng", "glm", "key", "http://localhost"));
        assertEquals("serpapi", SearchProviderFactory.pickProvider("serpapi", null, null, "http://localhost"));
    }

    /**
     * 有 GLM Key 时自动选智谱搜索（与推理共用 Key）。
     */
    @Test
    void autoSelectsZhipuWhenGlmKeyPresent() {
        // GLM_API_KEY 优先级最高 —— yagent 主流场景就是 GLM 用户
        assertEquals("zhipu", SearchProviderFactory.pickProvider(null, "glm-key", null, null));
        assertEquals("zhipu", SearchProviderFactory.pickProvider(null, "glm-key", "serp-key", "http://localhost"));
    }

    /**
     * 只有 SerpAPI Key 时选 serpapi。
     */
    @Test
    void autoSelectsSerpapiWhenOnlySerpKeyPresent() {
        assertEquals("serpapi", SearchProviderFactory.pickProvider(null, null, "any-key", null));
        assertEquals("serpapi", SearchProviderFactory.pickProvider("", "", "any-key", null));
    }

    /**
     * 只有 SearXNG URL 时选 searxng。
     */
    @Test
    void autoSelectsSearxngWhenOnlyUrlPresent() {
        assertEquals("searxng", SearchProviderFactory.pickProvider(null, null, null, "http://localhost:8888"));
        assertEquals("searxng", SearchProviderFactory.pickProvider(null, "", "", "http://localhost:8888"));
    }

    /**
     * 都没有时回退到智谱占位实现。
     */
    @Test
    void fallsBackToZhipuPlaceholder() {
        assertEquals("zhipu", SearchProviderFactory.pickProvider(null, null, null, null));
    }

    /**
     * 显式配置值归一成小写。
     */
    @Test
    void normalizesExplicitToLowercase() {
        assertEquals("searxng", SearchProviderFactory.pickProvider("SEARXNG", null, null, null));
        assertEquals("serpapi", SearchProviderFactory.pickProvider("  SerpAPI  ", null, null, null));
        assertEquals("zhipu", SearchProviderFactory.pickProvider("ZHIPU", null, null, null));
    }
}

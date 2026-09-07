package com.paicli.render;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class RendererFactoryTest {

    private String savedProp;

    @BeforeEach
    void saveProp() {
        savedProp = System.getProperty("paicli.renderer");
    }

    @AfterEach
    void restoreProp() {
        if (savedProp == null) {
            System.clearProperty("paicli.renderer");
        } else {
            System.setProperty("paicli.renderer", savedProp);
        }
    }

    /**
     * 未配置时默认 inline 渲染器。
     */
    @Test
    void defaultsToInlineWhenUnset() {
        System.clearProperty("paicli.renderer");
        // We can't easily clear env vars in tests; only verify property path
        assertEquals(RendererFactory.Mode.INLINE, RendererFactory.resolveMode());
    }

    /**
     * 配置 lanterna 解析为全屏 TUI。
     */
    @Test
    void propertyValueLanternaResolves() {
        System.setProperty("paicli.renderer", "lanterna");
        assertEquals(RendererFactory.Mode.LANTERNA, RendererFactory.resolveMode());
    }

    /**
     * 配置 plain 解析为纯文本渲染器。
     */
    @Test
    void propertyValuePlainResolves() {
        System.setProperty("paicli.renderer", "plain");
        assertEquals(RendererFactory.Mode.PLAIN, RendererFactory.resolveMode());
    }

    /**
     * 配置值不区分大小写。
     */
    @Test
    void propertyValueIsCaseInsensitive() {
        System.setProperty("paicli.renderer", "LANTERNA");
        assertEquals(RendererFactory.Mode.LANTERNA, RendererFactory.resolveMode());
    }

    /**
     * 未知配置值回退到 inline，而不是报错退出。
     */
    @Test
    void unknownValueFallsBackToInline() {
        System.setProperty("paicli.renderer", "weird");
        assertEquals(RendererFactory.Mode.INLINE, RendererFactory.resolveMode());
    }

    /**
     * tui 别名解析为 lanterna（兼容旧配置）。
     */
    @Test
    void tuiAliasResolvesToLanterna() {
        System.setProperty("paicli.renderer", "tui");
        assertEquals(RendererFactory.Mode.LANTERNA, RendererFactory.resolveMode());
    }

    /**
     * 创建 plain 渲染器。
     */
    @Test
    void createPlainReturnsPlainRenderer() {
        Renderer renderer = RendererFactory.create(RendererFactory.Mode.PLAIN, null);
        assertInstanceOf(PlainRenderer.class, renderer);
    }

    /**
     * 创建 inline 渲染器。
     */
    @Test
    void createInlineReturnsRendererInstance() {
        // Day 1 stub still returns PlainRenderer; Day 2 will swap to InlineRenderer.
        Renderer renderer = RendererFactory.create(RendererFactory.Mode.INLINE, null);
        assertInstanceOf(PlainRenderer.class, renderer);
    }
}

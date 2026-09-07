package com.paicli.tui;

import com.paicli.render.Renderer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LanternaRenderer 的轻量级测试 —— 主要覆盖类型契约。
 * 真实 GUI 行为依赖 alternate screen，不在 unit test 范围。
 */
class LanternaRendererTest {

    /**
     * 实现统一的 Renderer 接口。
     */
    @Test
    void implementsRendererInterface() {
        // 仅校验 LanternaRenderer 实现了 Renderer 契约（接口方法签名）。
        // 实例化需要真实终端，留给端到端手测 §8。
        assertTrue(Renderer.class.isAssignableFrom(LanternaRenderer.class));
    }

    /**
     * 提供接收 LanternaWindow 的公开构造器。
     */
    @Test
    void hasPublicConstructorAcceptingLanternaWindow() throws Exception {
        // 构造函数签名校验
        var ctor = LanternaRenderer.class.getConstructor(LanternaWindow.class);
        assertNotNull(ctor);
    }
}

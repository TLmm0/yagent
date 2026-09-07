package com.paicli.tui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TuiBootstrapTest {

    @AfterEach
    void tearDown() {
        System.clearProperty("paicli.tui");
        System.clearProperty("paicli.renderer");
    }

    /**
     * 默认走 CLI，不启用全屏 TUI。
     */
    @Test
    void shouldKeepCliByDefault() {
        System.clearProperty("paicli.tui");

        assertFalse(TuiBootstrap.shouldUseTui(null));
    }

    /**
     * 请求 TUI 但终端不支持时降级到 CLI，而不是启动失败。
     */
    @Test
    void shouldDegradeWhenTuiRequestedButTerminalUnavailable() {
        System.setProperty("paicli.tui", "true");
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(new ByteArrayOutputStream()));

            assertFalse(TuiBootstrap.shouldUseTui(null));
        } finally {
            System.setOut(originalOut);
        }
    }

    /**
     * 渲染模式为 lanterna 时启用 TUI。
     */
    @Test
    void shouldUseTuiWhenRendererModeIsLanterna() {
        System.setProperty("paicli.renderer", "lanterna");
        Terminal terminal = mock(Terminal.class);
        when(terminal.getSize()).thenReturn(new Size(120, 40));

        assertTrue(TuiBootstrap.shouldUseTui(terminal));
    }

    /**
     * 新的渲染模式配置优先于旧的 PAICLI_TUI 开关。
     */
    @Test
    void rendererModeOverridesLegacyTuiFlag() {
        System.setProperty("paicli.renderer", "inline");
        System.setProperty("paicli.tui", "true");

        assertFalse(TuiBootstrap.shouldUseTui(null));
    }
}

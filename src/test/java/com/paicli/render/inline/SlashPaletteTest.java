package com.paicli.render.inline;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlashPaletteTest {

    /**
     * 回车确认当前选中项。
     */
    @Test
    void enterConfirmsCurrentSelection() {
        int decision = SlashPalette.handleKey('\r', 2, 5);
        assertEquals(-2, decision);  // DECISION_CONFIRM
    }

    /**
     * ESC 取消面板。
     */
    @Test
    void escCancelsPalette() {
        int decision = SlashPalette.handleKey(-2, 0, 5);
        assertEquals(-1, decision);  // DECISION_CANCEL
    }

    /**
     * 数字键直接跳到对应序号。
     */
    @Test
    void numberKeyJumpsToIndex() {
        int decision = SlashPalette.handleKey('3', 0, 5);
        assertEquals(2, decision);  // index 2 (3rd item)
    }

    /**
     * 超出范围的数字键不生效，按普通输入处理。
     */
    @Test
    void numberKeyOutOfRangeFallsThrough() {
        int decision = SlashPalette.handleKey('9', 0, 3);
        // 9 - '1' = 8, 8 >= 3 → not direct selection, falls through to default
        assertTrue(decision != 8);
    }

    /**
     * 上方向键移动选择。
     */
    @Test
    void upArrowMovesSelection() {
        int decision = SlashPalette.handleKey(-3, 0, 5);
        assertEquals(-3, decision);  // DECISION_UP
    }

    /**
     * 下方向键移动选择。
     */
    @Test
    void downArrowMovesSelection() {
        int decision = SlashPalette.handleKey(-4, 0, 5);
        assertEquals(-4, decision);
    }

    /**
     * vim 风格 k 向上。
     */
    @Test
    void vimKeyKMovesUp() {
        int decision = SlashPalette.handleKey('k', 1, 5);
        assertEquals(-3, decision);
    }

    /**
     * vim 风格 j 向下。
     */
    @Test
    void vimKeyJMovesDown() {
        int decision = SlashPalette.handleKey('j', 1, 5);
        assertEquals(-4, decision);
    }

    /**
     * q 退出面板。
     */
    @Test
    void qExitsPalette() {
        int decision = SlashPalette.handleKey('q', 0, 5);
        assertEquals(-1, decision);
    }
}

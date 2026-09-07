package com.paicli.render.inline;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnsiSeqTest {

    private static final String ESC = "";

    /**
     * 光标保存/恢复用 DEC 序列。
     */
    @Test
    void cursorSaveAndRestoreUseDecCommands() {
        assertEquals(ESC + "7", AnsiSeq.SAVE_CURSOR);
        assertEquals(ESC + "8", AnsiSeq.RESTORE_CURSOR);
    }

    /**
     * 清行序列符合 ANSI 标准。
     */
    @Test
    void clearLineSequenceMatchesAnsiStandard() {
        assertEquals(ESC + "[2K", AnsiSeq.CLEAR_LINE);
    }

    /**
     * 滚动区域序列带上下边界参数。
     */
    @Test
    void scrollRegionEmitsTopAndBottomBoundaries() {
        assertEquals(ESC + "[1;23r", AnsiSeq.setScrollRegion(1, 23));
    }

    /**
     * 重置滚动区域是不带参数的 r。
     */
    @Test
    void resetScrollRegionIsBareR() {
        assertEquals(ESC + "[r", AnsiSeq.RESET_SCROLL_REGION);
    }

    /**
     * 移动光标用 1 基的行列号。
     * ANSI 是 1 基，写成 0 基会整体偏移一行一列。
     */
    @Test
    void moveCursorEmits1BasedRowCol() {
        assertEquals(ESC + "[24;1H", AnsiSeq.moveCursor(24, 1));
    }

    /**
     * 上移下移是两个不同序列。
     */
    @Test
    void moveUpAndDownAreSeparateSequences() {
        assertEquals(ESC + "[5A", AnsiSeq.moveUp(5));
        assertEquals(ESC + "[3B", AnsiSeq.moveDown(3));
    }

    /**
     * 反显开关分别是 7 和 27。
     */
    @Test
    void reverseTogglesAreOnAnd27() {
        assertEquals(ESC + "[7m", AnsiSeq.REVERSE_ON);
        assertEquals(ESC + "[27m", AnsiSeq.REVERSE_OFF);
    }

    /**
     * 隐藏/显示光标用 ?25 私有模式。
     */
    @Test
    void hideAndShowCursorUseQuestionMark25() {
        assertTrue(AnsiSeq.HIDE_CURSOR.endsWith("[?25l"));
        assertTrue(AnsiSeq.SHOW_CURSOR.endsWith("[?25h"));
    }
}

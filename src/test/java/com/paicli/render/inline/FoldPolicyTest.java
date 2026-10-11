package com.paicli.render.inline;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 折叠阈值。
 *
 * <p>改之前代码块和工具调用是<b>无条件折叠</b>的：三行的代码块也会被压成一行
 * {@code ⏵ code: java (3 行, ctrl+o to expand)}。折叠头自己就占一行，
 * 所以那种情况压缩比是 3:1 甚至 1:1，却强制用户多按一次键——纯负收益。</p>
 */
class FoldPolicyTest {

    @AfterEach
    void clearOverride() {
        System.clearProperty(FoldPolicy.PROPERTY);
    }

    /** 短内容不折。阈值是 200，几十行的代码块和工具结果都该直接铺开。 */
    @Test
    void shortContentIsNotFolded() {
        assertFalse(FoldPolicy.shouldFold(1), "一行内容折叠后还是一行，没有意义");
        assertFalse(FoldPolicy.shouldFold(3));
        assertFalse(FoldPolicy.shouldFold(50), "几十行也不折——翻屏比按 ctrl+o 便宜");
        assertFalse(FoldPolicy.shouldFold(150));
        assertFalse(FoldPolicy.shouldFold(FoldPolicy.DEFAULT_MIN_FOLD_LINES),
                "正好等于阈值时不折，阈值语义是「超过才折」");
    }

    /** 长内容照折。 */
    @Test
    void longContentIsStillFolded() {
        assertTrue(FoldPolicy.shouldFold(FoldPolicy.DEFAULT_MIN_FOLD_LINES + 1));
        assertTrue(FoldPolicy.shouldFold(5_000), "上千行的 dump 仍然要折");
    }

    /** 配 0 等于恢复旧的「一律折叠」行为。 */
    @Test
    void zeroThresholdFoldsEverything() {
        System.setProperty(FoldPolicy.PROPERTY, "0");
        assertEquals(0, FoldPolicy.minFoldLines());
        assertTrue(FoldPolicy.shouldFold(1));
    }

    /** 配一个很大的数等于关掉折叠。 */
    @Test
    void hugeThresholdDisablesFolding() {
        System.setProperty(FoldPolicy.PROPERTY, "100000");
        assertFalse(FoldPolicy.shouldFold(5_000));
    }

    /** 配错了要退回默认，不能让一个手滑的环境变量把渲染搞崩。 */
    @Test
    void invalidValueFallsBackToDefault() {
        System.setProperty(FoldPolicy.PROPERTY, "abc");
        assertEquals(FoldPolicy.DEFAULT_MIN_FOLD_LINES, FoldPolicy.minFoldLines());

        System.setProperty(FoldPolicy.PROPERTY, "-5");
        assertEquals(0, FoldPolicy.minFoldLines(), "负数收敛到 0，而不是变成永不折叠");
    }
}

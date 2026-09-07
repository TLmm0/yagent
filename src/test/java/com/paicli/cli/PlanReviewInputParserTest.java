package com.paicli.cli;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PlanReviewInputParserTest {

    /**
     * 空输入（直接回车）表示执行计划。
     */
    @Test
    void blankInputMeansExecute() {
        PlanReviewInputParser.Decision decision = PlanReviewInputParser.parse("   ");

        assertEquals(PlanReviewInputParser.DecisionType.EXECUTE, decision.type());
        assertNull(decision.feedback());
    }

    /**
     * 取消指令表示取消。
     */
    @Test
    void cancelInputMeansCancel() {
        PlanReviewInputParser.Decision decision = PlanReviewInputParser.parse("/cancel");

        assertEquals(PlanReviewInputParser.DecisionType.CANCEL, decision.type());
        assertNull(decision.feedback());
    }

    /**
     * ESC 表示取消。
     */
    @Test
    void escapeInputMeansCancel() {
        PlanReviewInputParser.Decision decision = PlanReviewInputParser.parse("\u001B");

        assertEquals(PlanReviewInputParser.DecisionType.CANCEL, decision.type());
        assertNull(decision.feedback());
    }

    /**
     * 普通文本表示补充信息并重新规划。
     */
    @Test
    void normalTextMeansSupplement() {
        PlanReviewInputParser.Decision decision = PlanReviewInputParser.parse("请先加一个 README 检查步骤");

        assertEquals(PlanReviewInputParser.DecisionType.SUPPLEMENT, decision.type());
        assertEquals("请先加一个 README 检查步骤", decision.feedback());
    }
}

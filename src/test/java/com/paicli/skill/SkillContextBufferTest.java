package com.paicli.skill;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SkillContextBufferTest {

    /**
     * drain 是一次性的，取完即清空。
     * skill 正文只注入一次，不能每轮重复占上下文。
     */
    @Test
    void drainIsOneShot() {
        SkillContextBuffer buffer = new SkillContextBuffer();
        buffer.push("web-access", "body content");

        String first = buffer.drain();
        assertTrue(first.contains("web-access"));
        assertTrue(first.contains("body content"));

        String second = buffer.drain();
        assertEquals("", second, "drain 后再次调用应为空");
    }

    /**
     * clear 重置缓冲。
     */
    @Test
    void clearResetsBuffer() {
        SkillContextBuffer buffer = new SkillContextBuffer();
        buffer.push("a", "body a");
        buffer.push("b", "body b");
        buffer.clear();
        assertTrue(buffer.isEmpty());
        assertEquals("", buffer.drain());
    }

    /**
     * 保持插入顺序。
     */
    @Test
    void preservesInsertionOrder() {
        SkillContextBuffer buffer = new SkillContextBuffer();
        buffer.push("alpha", "A");
        buffer.push("beta", "B");
        buffer.push("gamma", "C");

        String drained = buffer.drain();
        int alphaIdx = drained.indexOf("alpha");
        int betaIdx = drained.indexOf("beta");
        int gammaIdx = drained.indexOf("gamma");
        assertTrue(alphaIdx < betaIdx && betaIdx < gammaIdx, "应按 push 顺序输出");
    }

    /**
     * 最多同时缓存三个 skill。
     * 上限保护：skill 正文很长，不设限会挤爆上下文。
     */
    @Test
    void capsAtThreeSkills() {
        SkillContextBuffer buffer = new SkillContextBuffer();
        buffer.push("a", "A");
        buffer.push("b", "B");
        buffer.push("c", "C");
        buffer.push("d", "D");

        assertEquals(3, buffer.size());
        String drained = buffer.drain();
        assertFalse(drained.contains("# a"), "最旧的 skill 应被淘汰");
        assertTrue(drained.contains("b"));
        assertTrue(drained.contains("c"));
        assertTrue(drained.contains("d"));
    }

    /**
     * 重复 push 同名 skill 会替换并刷新位置。
     */
    @Test
    void duplicatePushReplacesAndRefreshes() {
        SkillContextBuffer buffer = new SkillContextBuffer();
        buffer.push("a", "old body");
        buffer.push("b", "B");
        buffer.push("a", "new body");

        String drained = buffer.drain();
        assertFalse(drained.contains("old body"));
        assertTrue(drained.contains("new body"));
        // 重复 push 后 a 应该排在 b 之后
        assertTrue(drained.indexOf("new body") > drained.indexOf("B"));
    }

    /**
     * prependTo 是三条执行路径（ReAct / Plan / Team）共用的前置入口。
     * buffer 为 null 或空时必须原样返回，日常每一轮都走这条分支。
     */
    @Test
    void prependToPassesContentThroughWhenNothingBuffered() {
        assertEquals("原始输入", SkillContextBuffer.prependTo(null, "原始输入"));
        assertEquals("原始输入", SkillContextBuffer.prependTo(null, "原始输入", "用户输入："));
        assertEquals("原始输入", SkillContextBuffer.prependTo(new SkillContextBuffer(), "原始输入"));
    }

    /**
     * 主 Agent 传标签，把用户原话和前面的 skill 说明书隔开；
     * Plan / SubAgent 的 content 是任务描述，不加标签。前置后缓冲区清空。
     */
    @Test
    void prependToAddsLabelOnlyWhenAsked() {
        SkillContextBuffer labeled = new SkillContextBuffer();
        labeled.push("web-access", "body content");
        String withLabel = SkillContextBuffer.prependTo(labeled, "打开这个页面", "用户输入：");
        assertTrue(withLabel.contains("web-access"));
        assertTrue(withLabel.endsWith("\n用户输入：\n打开这个页面"));
        assertTrue(labeled.isEmpty(), "前置后缓冲区应已清空");

        SkillContextBuffer unlabeled = new SkillContextBuffer();
        unlabeled.push("web-access", "body content");
        String withoutLabel = SkillContextBuffer.prependTo(unlabeled, "打开这个页面");
        assertTrue(withoutLabel.contains("web-access"));
        assertTrue(withoutLabel.endsWith("\n打开这个页面"));
        assertFalse(withoutLabel.contains("用户输入："));
    }

    /**
     * 非法参数被忽略，不抛异常。
     */
    @Test
    void ignoresInvalidPushArgs() {
        SkillContextBuffer buffer = new SkillContextBuffer();
        buffer.push(null, "body");
        buffer.push("", "body");
        buffer.push("ok", null);
        assertTrue(buffer.isEmpty());
    }
}

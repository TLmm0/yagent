package com.paicli.memory;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ExplicitMemoryHintsTest {

    /**
     * 用户明确说记一下时，才从中提取浏览器登录态偏好。
     */
    @Test
    void extractsYuqueLoginChromePreferenceFromExplicitRememberRequest() {
        String fact = ExplicitMemoryHints.browserLoginFact(
                "你可以直接复用我已经登录的Chrome，记一下",
                List.of("请打开 https://www.yuque.com/team-docs/guide 这个语雀文档")
        );

        assertEquals("访问 yuque.com（语雀）时优先复用用户已登录的 Chrome 登录态。", fact);
    }

    /**
     * 浏览器偏好的关键词兜底没有明确保存意图时不提取。
     * 模型仍可自行判断是否调用 save_memory，这里只约束不经过模型的代码写入。
     */
    @Test
    void ignoresBrowserPreferenceWithoutExplicitRememberIntent() {
        String fact = ExplicitMemoryHints.browserLoginFact(
                "你可以直接复用我已经登录的Chrome",
                List.of("https://www.yuque.com/team-docs/guide")
        );

        assertNull(fact);
    }

    /**
     * 识别不出具体站点时退回通用的浏览器登录偏好。
     */
    @Test
    void fallsBackToGenericBrowserLoginPreferenceWhenNoSiteIsKnown() {
        String fact = ExplicitMemoryHints.browserLoginFact(
                "以后需要登录态时可以直接用我已经登录的 Chrome，记住",
                List.of()
        );

        assertEquals("用户明确允许在需要登录态的网站访问中复用已登录 Chrome。", fact);
    }
}

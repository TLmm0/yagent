package com.paicli.browser;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BrowserSessionTest {

    /**
     * 默认 isolated 模式。
     * 不主动碰用户的浏览器，是默认安全姿态。
     */
    @Test
    void startsInIsolatedMode() {
        BrowserSession session = new BrowserSession();

        assertEquals(BrowserMode.ISOLATED, session.mode());
        assertNull(session.browserUrl());
        assertTrue(session.agentOpenedTabs().isEmpty());
    }

    /**
     * 切到 shared 时重置导航与标签状态。
     */
    @Test
    void switchToSharedResetsNavigationAndTabs() {
        BrowserSession session = new BrowserSession();
        session.rememberNavigation("https://example.com");
        session.recordOpenedTab("page-1");

        session.switchToShared("http://127.0.0.1:9222");

        assertEquals(BrowserMode.SHARED, session.mode());
        assertEquals("http://127.0.0.1:9222", session.browserUrl());
        assertNull(session.lastNavigatedUrl());
        assertTrue(session.agentOpenedTabs().isEmpty());
    }

    /**
     * 切回 isolated 时清理 shared 状态。
     */
    @Test
    void switchToIsolatedClearsSharedState() {
        BrowserSession session = new BrowserSession();
        session.switchToShared("http://127.0.0.1:9222");
        session.rememberNavigation("https://example.com");
        session.recordOpenedTab("page-1");

        session.switchToIsolated();

        assertEquals(BrowserMode.ISOLATED, session.mode());
        assertNull(session.browserUrl());
        assertNull(session.lastNavigatedUrl());
        assertTrue(session.agentOpenedTabs().isEmpty());
    }

    /**
     * 记录哪些标签是 agent 自己开的。
     * 关闭权限判断完全依赖这个归属记录。
     */
    @Test
    void recordsAgentOpenedTabs() {
        BrowserSession session = new BrowserSession();

        session.recordOpenedTab("page-1");

        assertTrue(session.isAgentOpenedTab("page-1"));
        assertEquals("page-1", session.currentPageId());
        assertTrue(session.hasAgentOwnedCurrentPage());
        assertFalse(session.isAgentOpenedTab("page-2"));
    }

    /**
     * 选择或遗忘标签后归属信息仍准确。
     */
    @Test
    void selectingOrForgettingTabsKeepsCurrentOwnershipAccurate() {
        BrowserSession session = new BrowserSession();
        session.recordOpenedTab("page-1");
        session.recordOpenedTab("page-2");

        session.selectTab("page-1");
        assertEquals("page-1", session.currentPageId());

        session.forgetTab("page-1");
        assertNull(session.currentPageId());
        assertFalse(session.hasAgentOwnedCurrentPage());
        assertTrue(session.isAgentOpenedTab("page-2"));
    }

    /**
     * 外部拿到的标签集合不能反过来改会话状态。
     * 防御性拷贝：会话状态是权限判断的依据，不能被调用方篡改。
     */
    @Test
    void returnedTabSetCannotMutateSession() {
        BrowserSession session = new BrowserSession();
        session.recordOpenedTab("page-1");

        assertThrows(UnsupportedOperationException.class, () -> session.agentOpenedTabs().add("page-2"));
        assertFalse(session.isAgentOpenedTab("page-2"));
    }
}

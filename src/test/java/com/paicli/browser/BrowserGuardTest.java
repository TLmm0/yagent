package com.paicli.browser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BrowserGuardTest {

    /**
     * shared 模式下只允许关闭 agent 自己开的标签页。
     */
    @Test
    void closePageAllowsAgentOpenedTabInSharedMode(@TempDir Path tempDir) {
        BrowserSession session = sharedSession();
        session.recordOpenedTab("page-1");
        BrowserGuard guard = guard(session, tempDir);

        BrowserCheckResult result = guard.check("mcp__chrome-devtools__close_page", "{\"pageIdx\":\"page-1\"}", true);

        assertFalse(result.blocked());
    }

    /**
     * shared 模式下禁止关闭用户自己的标签页。
     * 这是不可逆的破坏：用户可能正在那个页面上工作。
     */
    @Test
    void closePageBlocksNonAgentTabInSharedMode(@TempDir Path tempDir) {
        BrowserGuard guard = guard(sharedSession(), tempDir);

        BrowserCheckResult result = guard.check("mcp__chrome-devtools__close_page", "{\"pageIdx\":\"page-9\"}", true);

        assertTrue(result.blocked());
        assertTrue(result.reason().contains("拒绝关闭"));
    }

    /**
     * isolated 模式下浏览器是 agent 独占的，关闭不受限。
     */
    @Test
    void closePageAllowsInIsolatedMode(@TempDir Path tempDir) {
        BrowserGuard guard = guard(new BrowserSession(), tempDir);

        BrowserCheckResult result = guard.check("mcp__chrome-devtools__close_page", "{\"pageIdx\":\"page-9\"}", true);

        assertFalse(result.blocked());
    }

    /**
     * 敏感页面上的写操作需要逐次审批。
     */
    @Test
    void sensitiveWriteToolRequiresPerCallApproval(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://example.com/admin/*\n");
        BrowserSession session = sharedSession();
        session.recordOpenedTab("page-1");
        session.rememberNavigation("https://example.com/admin/users");
        BrowserGuard guard = new BrowserGuard(session, new SensitivePagePolicy(rules));

        BrowserCheckResult result = guard.check("mcp__chrome-devtools__click", "{\"uid\":\"1\"}", true);

        assertTrue(result.requiresPerCallApproval());
        assertTrue(result.sensitiveNotice().contains("example.com"));
    }

    /**
     * 敏感页面上的读操作不需要逐次审批。
     * 读写分级：看一眼和改一下的风险量级不同。
     */
    @Test
    void sensitiveReadToolDoesNotRequirePerCallApproval(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://example.com/admin/*\n");
        BrowserSession session = sharedSession();
        session.recordOpenedTab("page-1");
        session.rememberNavigation("https://example.com/admin/users");
        BrowserGuard guard = new BrowserGuard(session, new SensitivePagePolicy(rules));

        BrowserCheckResult result = guard.check("mcp__chrome-devtools__take_snapshot", "{}", true);

        assertFalse(result.requiresPerCallApproval());
        assertFalse(result.blocked());
    }

    /**
     * 导航到敏感 URL 本身不拦，之后的写操作才拦。
     */
    @Test
    void navigateSensitiveUrlRequiresApprovalOnlyForWriteToolLater(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://example.com/admin/*\n");
        BrowserSession session = sharedSession();
        session.recordOpenedTab("page-1");
        BrowserGuard guard = new BrowserGuard(session, new SensitivePagePolicy(rules));

        BrowserCheckResult result = guard.check("mcp__chrome-devtools__navigate_page",
                "{\"url\":\"https://example.com/admin/users\"}", true);

        assertFalse(result.requiresPerCallApproval());
        assertTrue(result.metadata().sensitive());
    }

    /**
     * 执行后记录导航状态，供后续分级暴露判断使用。
     */
    @Test
    void applyAfterExecutionRecordsNavigation(@TempDir Path tempDir) {
        BrowserSession session = sharedSession();
        BrowserGuard guard = guard(session, tempDir);

        guard.applyAfterExecution("mcp__chrome-devtools__navigate_page",
                "{\"url\":\"https://example.com\"}", "ok");

        assertEquals("https://example.com", session.lastNavigatedUrl());
    }

    /**
     * 从执行结果里解析出新页面 id 并记录归属。
     */
    @Test
    void applyAfterExecutionRecordsNewPageIdFromResult(@TempDir Path tempDir) {
        BrowserSession session = sharedSession();
        BrowserGuard guard = guard(session, tempDir);

        guard.applyAfterExecution("mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com\"}", "created page-7");

        assertTrue(session.isAgentOpenedTab("page-7"));
    }

    /**
     * 导航失败不建立会话状态。
     * 失败了却记成已就绪，会让后续读取工具被错误解锁。
     */
    @Test
    void failedNavigationDoesNotEstablishSessionState(@TempDir Path tempDir) {
        BrowserSession session = sharedSession();
        BrowserGuard guard = guard(session, tempDir);

        guard.applyAfterExecution("mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com\"}",
                "# Pages\n7: https://private.example [selected]", false);

        assertNull(session.lastNavigatedUrl());
        assertFalse(session.hasAgentOwnedCurrentPage());
    }

    /**
     * 导航回执里不能泄漏用户其它标签页的信息。
     */
    @Test
    void navigationReceiptDoesNotLeakOtherSharedTabs(@TempDir Path tempDir) {
        BrowserGuard guard = guard(sharedSession(), tempDir);

        String safe = guard.sanitizeResult("mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com\"}",
                "# Pages\n1: https://mail.example/private\n2: https://example.com [selected]", true);

        assertTrue(safe.contains("https://example.com"));
        assertTrue(safe.contains("page 2"));
        assertFalse(safe.contains("mail.example"));
        assertFalse(safe.contains("# Pages"));
    }

    /**
     * shared 模式下非 agent 页面禁止导航和写，只放行明确的读路径。
     */
    @Test
    void sharedNonOwnedPageBlocksNavigationAndWritesButAllowsExplicitReadPath(@TempDir Path tempDir) {
        BrowserGuard guard = guard(sharedSession(), tempDir);

        assertTrue(guard.check("mcp__chrome-devtools__navigate_page",
                "{\"url\":\"https://example.com\"}", false).blocked());
        assertTrue(guard.check("mcp__chrome-devtools__click", "{\"uid\":\"1\"}", false).blocked());
        assertFalse(guard.check("mcp__chrome-devtools__take_snapshot", "{}", false).blocked());
    }

    /**
     * 非浏览器工具不受此守卫影响。
     */
    @Test
    void nonChromeToolIsIgnored(@TempDir Path tempDir) {
        BrowserGuard guard = guard(sharedSession(), tempDir);

        BrowserCheckResult result = guard.check("mcp__other__click", "{}", true);

        assertFalse(result.blocked());
        assertNull(result.metadata());
    }

    /**
     * 参数 JSON 非法时不抛异常。
     * 守卫崩溃等于整条防线失效，必须容错。
     */
    @Test
    void malformedJsonDoesNotThrow(@TempDir Path tempDir) {
        BrowserSession session = sharedSession();
        session.recordOpenedTab("page-1");
        BrowserGuard guard = guard(session, tempDir);

        BrowserCheckResult result = guard.check("mcp__chrome-devtools__click", "not-json", true);

        assertFalse(result.blocked());
    }

    private static BrowserSession sharedSession() {
        BrowserSession session = new BrowserSession();
        session.switchToShared("http://127.0.0.1:9222");
        return session;
    }

    private static BrowserGuard guard(BrowserSession session, Path tempDir) {
        return new BrowserGuard(session, new SensitivePagePolicy(tempDir.resolve("missing.txt")));
    }
}

package com.paicli.browser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SensitivePagePolicyTest {

    /**
     * 内置规则命中 GitHub 设置页。
     */
    @Test
    void matchesDefaultGithubSettingsRule(@TempDir Path tempDir) {
        SensitivePagePolicy policy = new SensitivePagePolicy(tempDir.resolve("missing.txt"));

        assertTrue(policy.isSensitive("https://github.com/settings/profile"));
    }

    /**
     * 内置规则命中仓库设置页。
     */
    @Test
    void matchesDefaultRepoSettingsRule(@TempDir Path tempDir) {
        SensitivePagePolicy policy = new SensitivePagePolicy(tempDir.resolve("missing.txt"));

        assertTrue(policy.isSensitive("https://github.com/owner/repo/settings/actions"));
    }

    /**
     * 普通 GitHub 页面不误判为敏感。
     */
    @Test
    void doesNotMatchNormalGithubPage(@TempDir Path tempDir) {
        SensitivePagePolicy policy = new SensitivePagePolicy(tempDir.resolve("missing.txt"));

        assertFalse(policy.isSensitive("https://github.com/owner/repo"));
    }

    /**
     * 加载用户自定义规则文件。
     */
    @Test
    void loadsUserRules(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://example.com/private/*\n");
        SensitivePagePolicy policy = new SensitivePagePolicy(rules);

        assertTrue(policy.isSensitive("https://example.com/private/a"));
    }

    /**
     * 规则文件里的空行和注释行被忽略。
     */
    @Test
    void ignoresBlankAndCommentLines(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "\n# comment\n*://example.com/admin/*\n");
        SensitivePagePolicy policy = new SensitivePagePolicy(rules);

        assertTrue(policy.isSensitive("https://example.com/admin/index"));
        assertFalse(policy.isSensitive("https://example.com/comment"));
    }

    /**
     * 用户规则文件缺失时保留内置默认规则。
     * 不能因为没配置就把整条防线关掉。
     */
    @Test
    void missingUserFileKeepsDefaults(@TempDir Path tempDir) {
        SensitivePagePolicy policy = new SensitivePagePolicy(tempDir.resolve("missing.txt"));

        assertTrue(policy.isSensitive("https://paypal.com/home"));
    }

    /**
     * 规则匹配不区分大小写。
     */
    @Test
    void matchingIsCaseInsensitive(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://Example.COM/Admin/*\n");
        SensitivePagePolicy policy = new SensitivePagePolicy(rules);

        assertTrue(policy.isSensitive("https://example.com/admin/users"));
    }

    /**
     * 通配符 ? 匹配单个字符。
     */
    @Test
    void questionMarkMatchesSingleCharacter(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://example.com/user?/settings\n");
        SensitivePagePolicy policy = new SensitivePagePolicy(rules);

        assertTrue(policy.isSensitive("https://example.com/user1/settings"));
        assertFalse(policy.isSensitive("https://example.com/user12/settings"));
    }

    /**
     * 规则里的正则元字符被转义。
     * 规则是 glob 语义，不能让用户写的点号意外变成任意字符。
     */
    @Test
    void regexCharactersAreEscaped(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://example.com/a+b/*\n");
        SensitivePagePolicy policy = new SensitivePagePolicy(rules);

        assertTrue(policy.isSensitive("https://example.com/a+b/x"));
        assertFalse(policy.isSensitive("https://example.com/aaab/x"));
    }

    /**
     * 命中时返回具体是哪条规则，便于向用户解释。
     */
    @Test
    void matchReturnsPattern(@TempDir Path tempDir) throws Exception {
        Path rules = tempDir.resolve("sensitive_patterns.txt");
        Files.writeString(rules, "*://example.com/billing/*\n");
        SensitivePagePolicy policy = new SensitivePagePolicy(rules);

        SensitivePagePolicy.MatchResult result = policy.match("https://example.com/billing/card");

        assertTrue(result.matched());
        assertEquals("*://example.com/billing/*", result.pattern());
    }
}

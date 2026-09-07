package com.paicli.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkPolicyTest {

    private final NetworkPolicy policy = new NetworkPolicy();

    /**
     * 空 URL 拒绝。
     */
    @Test
    void rejectsBlankUrl() {
        assertNotNull(policy.checkUrl(null));
        assertNotNull(policy.checkUrl(""));
        assertNotNull(policy.checkUrl("   "));
    }

    /**
     * 拒绝 file:// —— 否则可以借 web_fetch 读任意本地文件，绕过 PathGuard。
     */
    @Test
    void rejectsFileScheme() {
        String reason = policy.checkUrl("file:///etc/passwd");
        assertNotNull(reason);
        assertTrue(reason.contains("scheme"));
    }

    /**
     * 拒绝 ftp:// 等非 HTTP 协议。
     */
    @Test
    void rejectsFtpScheme() {
        String reason = policy.checkUrl("ftp://example.com/data");
        assertNotNull(reason);
        assertTrue(reason.contains("scheme"));
    }

    /**
     * 按主机名拒绝 localhost。
     */
    @Test
    void rejectsLocalhostByName() {
        assertNotNull(policy.checkUrl("http://localhost:8080/api"));
        assertNotNull(policy.checkUrl("https://my.localhost/secret"));
    }

    /**
     * 按 IP 拒绝回环地址。
     * 与上一条成对：只挡名字或只挡 IP 都能被另一种写法绕过。
     */
    @Test
    void rejectsLoopbackByIp() {
        assertNotNull(policy.checkUrl("http://127.0.0.1/admin"));
    }

    /**
     * 拒绝 0.0.0.0 这类任意本地地址。
     */
    @Test
    void rejectsAnyLocal() {
        assertNotNull(policy.checkUrl("http://0.0.0.0/"));
    }

    /**
     * 拒绝内网网段 —— 防 SSRF 打内部服务。
     */
    @Test
    void rejectsSiteLocal() {
        // 192.168.x.x 是 site-local
        assertNotNull(policy.checkUrl("http://192.168.0.1/"));
    }

    /**
     * 公网 HTTPS 正常放行。
     */
    @Test
    void allowsPublicHttps() {
        assertNull(policy.checkUrl("https://example.com/path"));
        assertNull(policy.checkUrl("https://docs.example.com"));
    }

    /**
     * 单位时间内超过次数上限后限流。
     */
    @Test
    void rateLimitTriggersAfterMaxPerWindow() {
        NetworkPolicy bucket = new NetworkPolicy(60_000L, 3);
        assertNull(bucket.acquire());
        assertNull(bucket.acquire());
        assertNull(bucket.acquire());
        String denied = bucket.acquire();
        assertNotNull(denied);
        assertTrue(denied.contains("过于频繁"));
    }
}

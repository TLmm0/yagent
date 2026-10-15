package com.paicli.web;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 基础 HTTP 抓取器：拿 URL → 字节流 → 字符串。
 *
 * 边界：
 * <ul>
 *   <li>5MB 响应体上限，超出截断（流式读，避免 OOM）</li>
 *   <li>30s 整体超时（OkHttp callTimeout）</li>
 *   <li>不处理 JS 渲染、不处理登录态 —— 那是第 13/14 期的事</li>
 *   <li>遇到 4xx/5xx 直接抛 IOException，由调用方决定如何向用户呈现</li>
 *   <li>重定向自己跟，最多 {@value #MAX_REDIRECTS} 跳，每一跳都过调用方给的检查。OkHttp 默认自动跟随，
 *       调用方只查得到第一跳：一个公网地址 302 到 {@code http://169.254.169.254/} 或 {@code localhost}
 *       就能绕过 {@link NetworkPolicy} 的内网拦截（SSRF）。返回的 url 是最终落地的地址</li>
 * </ul>
 *
 * 字符集解析：优先 Content-Type charset，其次 HTML meta（Jsoup 会兜底处理），
 * 全失败用 UTF-8。这里只负责拿到字符串，meta 嗅探在 {@link HtmlExtractor} 里做。
 */
public class WebFetcher {

    private static final Logger log = LoggerFactory.getLogger(WebFetcher.class);
    public static final int DEFAULT_MAX_BYTES = 5 * 1024 * 1024;
    private static final long DEFAULT_TIMEOUT_SECONDS = 30L;
    static final int MAX_REDIRECTS = 5;

    private final OkHttpClient httpClient;
    private final int maxBytes;

    public WebFetcher() {
        this(DEFAULT_MAX_BYTES);
    }

    public WebFetcher(int maxBytes) {
        this(maxBytes, new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build());
    }

    WebFetcher(int maxBytes, OkHttpClient httpClient) {
        this.maxBytes = maxBytes;
        // 不论传进来的 client 怎么配，重定向都由 fetch() 自己逐跳处理
        this.httpClient = httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    public RawResponse fetch(String url) throws IOException {
        return fetch(url, next -> null);
    }

    /**
     * @param redirectCheck 每次准备跟随重定向前调用，参数是下一跳的完整 URL；返回非 null 表示拒绝及原因
     */
    public RawResponse fetch(String url, Function<String, String> redirectCheck) throws IOException {
        List<String> redirects = new ArrayList<>();
        String current = url;
        for (int hop = 0; ; hop++) {
            Request request = new Request.Builder()
                    .url(current)
                    .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.9")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .header("User-Agent",
                            "Mozilla/5.0 (compatible; paicli-web-fetch/1.0)")
                    .get()
                    .build();
            log.info("web_fetch: GET {}", current);
            try (Response response = httpClient.newCall(request).execute()) {
                if (response.isRedirect()) {
                    String next = redirectTarget(response);
                    if (hop >= MAX_REDIRECTS) {
                        throw new IOException("重定向超过 " + MAX_REDIRECTS + " 次，已停止");
                    }
                    String reason = redirectCheck == null ? null : redirectCheck.apply(next);
                    if (reason != null) {
                        throw new IOException("重定向到 " + next + " 被拒绝: " + reason);
                    }
                    redirects.add(next);
                    current = next;
                    continue;
                }
                return read(current, response, redirects);
            }
        }
    }

    private static String redirectTarget(Response response) throws IOException {
        String location = response.header("Location");
        HttpUrl next = location == null ? null : response.request().url().resolve(location);
        if (next == null) {
            throw new IOException("HTTP " + response.code() + " 重定向缺少有效的 Location");
        }
        return next.toString();
    }

    private RawResponse read(String url, Response response, List<String> redirects) throws IOException {
        if (!response.isSuccessful()) {
            throw new IOException("HTTP " + response.code() + " " + response.message());
        }
        ResponseBody body = response.body();
        if (body == null) {
            throw new IOException("响应体为空");
        }

        Charset charset = resolveCharset(response, body);
        byte[] bytes = readBounded(body.byteStream());
        boolean truncated = bytes.length >= maxBytes;
        String text = new String(bytes, charset);
        String contentType = response.header("Content-Type", "");
        return new RawResponse(url, text, contentType, charset.name(), truncated, List.copyOf(redirects));
    }

    private Charset resolveCharset(Response response, ResponseBody body) {
        try {
            if (body.contentType() != null && body.contentType().charset() != null) {
                return body.contentType().charset();
            }
        } catch (Exception ignored) {
        }
        return StandardCharsets.UTF_8;
    }

    private byte[] readBounded(InputStream input) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int n;
        while ((n = input.read(buffer)) != -1) {
            int remaining = maxBytes - total;
            if (remaining <= 0) {
                break;
            }
            int writeLen = Math.min(n, remaining);
            out.write(buffer, 0, writeLen);
            total += writeLen;
            if (total >= maxBytes) {
                break;
            }
        }
        return out.toByteArray();
    }

    /** @param url 最终落地的地址；{@code redirects} 是依次跟随过的跳转目标，没跳转时为空 */
    public record RawResponse(String url, String body, String contentType, String charset, boolean truncated,
                              List<String> redirects) {
        public RawResponse(String url, String body, String contentType, String charset, boolean truncated) {
            this(url, body, contentType, charset, truncated, List.of());
        }
    }
}

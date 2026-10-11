package com.paicli.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * 余额 / 配额端点的共用 GET。
 *
 * <p>单独拉出来是因为各家的<b>鉴权写法不一致</b>：多数是 {@code Authorization: Bearer <key>}，
 * 而智谱是把 key 原样放进 {@code Authorization}（不带 Bearer 前缀）。这个差异写错了
 * 只会得到一个 401，和"没配 key"的症状分不开，排查成本很高，所以用 {@link Auth} 显式表达。</p>
 *
 * <p>超时取得很短：这是用户敲 {@code /balance} 之后同步等待的请求，
 * 卡十几秒不如早点告诉他查不到。</p>
 */
final class BalanceHttp {

    /** 鉴权写法。默认 {@link #BEARER}，{@link #RAW} 只用于智谱。 */
    enum Auth {
        BEARER,
        RAW
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build();

    private BalanceHttp() {
    }

    /**
     * @throws IOException 网络失败、非 2xx、或响应不是合法 JSON。调用方应转成
     *                     {@link AccountBalance#error} 而不是让它冒到交互主循环。
     */
    static JsonNode get(String url, String apiKey, Auth auth) throws IOException {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IOException("未配置 API Key");
        }
        Request request = new Request.Builder()
                .url(url)
                .header("Authorization", auth == Auth.RAW ? apiKey : "Bearer " + apiKey)
                .header("Accept", "application/json")
                .get()
                .build();
        try (Response response = CLIENT.newCall(request).execute()) {
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string();
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code()
                        + (text.isBlank() ? "" : " - " + truncate(text)));
            }
            if (text.isBlank()) {
                throw new IOException("响应为空");
            }
            return MAPPER.readTree(text);
        }
    }

    /** 错误信息会原样进终端，截断避免把一整页 HTML 错误页刷出来。 */
    private static String truncate(String text) {
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 200 ? oneLine : oneLine.substring(0, 200) + "…";
    }
}

package com.paicli.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * 解析智谱 Coding Plan 搜索 MCP（{@code web_search_prime}）的返回。
 *
 * <p>为什么要单独解析：这个 MCP 的 text 内容不是自然语言，而是一段 JSON 字符串字面量，
 * 里面再包一个 {@code [{"title","link","content",...}]} 数组。按普通 MCP 文本处理的话，
 * 链接只是正文里的字符，{@code TurnToolPolicy} 不认它是搜索结果，模型接着 web_fetch 会被
 * {@code UNGROUNDED_URL} 拒绝。解析成 {@link SearchResult} 后，链接走和内置搜索一样的结构化授信。</p>
 *
 * <p>只认 {@code link} 字段；正文、标题里出现的 URL 不算，和其它 provider 的规则一致。</p>
 */
public final class WebSearchPrimeResults {

    /** MCP 工具名后缀；server 名由用户在 mcp.json 里起，不固定。 */
    public static final String TOOL_SUFFIX = "__web_search_prime";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WebSearchPrimeResults() {
    }

    public static boolean isSearchPrimeTool(String toolName) {
        return toolName != null && toolName.toLowerCase(java.util.Locale.ROOT).endsWith(TOOL_SUFFIX);
    }

    /**
     * 返回 {@code null} 表示不是预期结构（报错文本、格式变了），调用方应当当作这条路走不通；
     * 返回空列表表示确实没搜到。两者要分开：没搜到时不该再退回别的 provider 报一个无关的错。
     */
    public static List<SearchResult> parse(String text) {
        JsonNode array = toArray(text);
        if (array == null) {
            return null;
        }
        List<SearchResult> results = new ArrayList<>();
        for (JsonNode item : array) {
            String link = item.path("link").asText("");
            if (link.isBlank()) {
                continue;
            }
            results.add(SearchResult.of(
                    results.size() + 1,
                    item.path("title").asText(""),
                    link,
                    item.path("content").asText("")));
        }
        return results;
    }

    private static JsonNode toArray(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(text.trim());
            // 外层是 JSON 字符串字面量时再解一层
            if (node != null && node.isTextual()) {
                node = MAPPER.readTree(node.asText());
            }
            return node != null && node.isArray() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }
}

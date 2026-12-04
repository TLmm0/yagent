package com.paicli.render.inline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.llm.LlmClient;
import com.paicli.util.AnsiStyle;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把一组工具调用渲染成 {@link FoldableBlock}。
 *
 * <p>折叠态：{@code ⏵ 读取 3 个文件 (ctrl+o to expand)}<br>
 * 展开态：原 PlainRenderer 风格的工具标签 + 缩进的关键参数 + 折叠提示。
 *
 * <p>每次调用产生一个 block 并立即渲染折叠态，注册到 {@link BlockRegistry}。
 */
public final class ToolCallRenderer {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PrintStream out;
    private final BlockRegistry registry;

    public ToolCallRenderer(PrintStream out, BlockRegistry registry) {
        this.out = out;
        this.registry = registry;
    }

    public void render(List<LlmClient.ToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return;
        }
        Map<String, List<LlmClient.ToolCall>> grouped = group(toolCalls);
        String header = collapsedHeader(grouped);
        List<String> expanded = expandedLines(grouped);

        // 一两行的工具调用不值得折：折叠头本身就占一行，压完还得多按一次 ctrl+o。
        // 真正需要折的是一次调十几个工具、参数又长的那种。
        if (!FoldPolicy.shouldFold(expanded.size())) {
            synchronized (out) {
                for (String line : expanded) {
                    out.println(line);
                }
                out.flush();
            }
            return;
        }

        FoldableBlock block = new FoldableBlock(out, header, expanded);
        registry.register(block);
        block.renderInitial();
    }

    static Map<String, List<LlmClient.ToolCall>> group(List<LlmClient.ToolCall> toolCalls) {
        Map<String, List<LlmClient.ToolCall>> grouped = new LinkedHashMap<>();
        for (LlmClient.ToolCall tc : toolCalls) {
            grouped.computeIfAbsent(tc.name(), k -> new ArrayList<>()).add(tc);
        }
        return grouped;
    }

    static String collapsedHeader(Map<String, List<LlmClient.ToolCall>> grouped) {
        if (grouped.size() == 1) {
            var entry = grouped.entrySet().iterator().next();
            String label = toolCollapsedLabel(entry.getKey(), entry.getValue());
            return AnsiStyle.subtle("⏵ " + stripPrefixIcon(label) + " (ctrl+o to expand)");
        }
        int totalCalls = grouped.values().stream().mapToInt(List::size).sum();
        List<String> parts = new ArrayList<>();
        int shown = 0;
        for (var entry : grouped.entrySet()) {
            if (shown >= 3) {
                parts.add("+" + (grouped.size() - shown) + " 组");
                break;
            }
            parts.add(stripPrefixIcon(toolCollapsedLabel(entry.getKey(), entry.getValue())));
            shown++;
        }
        String joined = String.join(" · ", parts);
        if (joined.length() > 84) {
            joined = joined.substring(0, 81) + "...";
        }
        return AnsiStyle.subtle("⏵ " + joined + " (" + grouped.size() + " 组工具调用 / "
                + totalCalls + " 次, ctrl+o to expand)");
    }

    static List<String> expandedLines(Map<String, List<LlmClient.ToolCall>> grouped) {
        List<String> lines = new ArrayList<>();
        for (var group : grouped.entrySet()) {
            String toolName = group.getKey();
            List<LlmClient.ToolCall> calls = group.getValue();
            lines.add(AnsiStyle.subtle("  " + toolLabel(toolName, calls.size())));
            for (LlmClient.ToolCall tc : calls) {
                String detail = extractKeyParam(toolName, tc.arguments());
                if (!detail.isEmpty()) {
                    lines.add(AnsiStyle.subtle("    └ " + detail));
                }
            }
        }
        return lines;
    }

    /** 移除 emoji 前缀（折叠态视觉更紧凑），如 "📖 读取 3 个文件" → "读取 3 个文件"。 */
    private static String stripPrefixIcon(String label) {
        if (label == null || label.isEmpty()) {
            return "";
        }
        int firstSpace = label.indexOf(' ');
        if (firstSpace < 0) {
            return label;
        }
        // 仅当第一个 token 是 emoji（高 Unicode）时才剥离
        int cp = label.codePointAt(0);
        if (cp >= 0x2600 && cp <= 0x1FAFF) {
            return label.substring(firstSpace + 1);
        }
        return label;
    }

    static String toolLabel(String toolName, int count) {
        return switch (toolName) {
            case "read_file" -> "📖 读取 " + count + " 个文件";
            case "write_file" -> "✏️ 写入 " + count + " 个文件";
            case "edit_file" -> "✏️ 修改 " + count + " 个文件";
            case "list_dir" -> "📂 列出 " + count + " 个目录";
            case "glob_files" -> "🔍 查找文件 " + count + " 次";
            case "grep_code" -> "🔎 搜索代码 " + count + " 次";
            case "execute_command" -> "⚡ 执行 " + count + " 条命令";
            case "create_project" -> "🏗️ 创建 " + count + " 个项目";
            case "web_search" -> "🌐 联网搜索 " + count + " 次";
            case "web_fetch" -> "📰 抓取 " + count + " 个网页";
            case "save_memory" -> "💾 保存长期记忆 " + count + " 条";
            case "recall_memory" -> "🧠 召回记忆 " + count + " 次";
            case "load_skill" -> "📚 加载技能 " + count + " 个";
            case "spawn_agent" -> "🕵️ 子 Agent 探索 " + count + " 次";
            case "revert_turn" -> "⏪ 回滚修改 " + count + " 次";
            default -> toolName != null && toolName.startsWith("mcp__")
                    ? formatMcpLabel(toolName, count)
                    : "🔧 " + toolName + " × " + count;
        };
    }

    static String toolCollapsedLabel(String toolName, List<LlmClient.ToolCall> calls) {
        int count = calls == null ? 0 : calls.size();
        String label = toolLabel(toolName, count);
        if (calls == null || calls.isEmpty()) {
            return label;
        }
        if (count > 1) {
            List<String> targets = new ArrayList<>();
            for (LlmClient.ToolCall tc : calls) {
                String d = compactTarget(toolName, extractKeyParam(toolName, tc.arguments()));
                if (!d.isEmpty() && !targets.contains(d)) {
                    targets.add(d);
                    if (targets.size() >= 3) {
                        break;
                    }
                }
            }
            if (targets.isEmpty()) {
                return label;
            }
            String preview = String.join(", ", targets);
            if (count > targets.size()) {
                preview += " 等";
            }
            return label + " · " + preview;
        }
        String detail = extractKeyParam(toolName, calls.get(0).arguments());
        if (detail.isBlank()) {
            return label;
        }
        return switch (toolName) {
            case "web_search" -> "🌐 WebSearch(\"" + detail + "\")";
            case "web_fetch" -> "📰 WebFetch(" + compactUrl(detail) + ")";
            case "read_file" -> "📖 ReadFile(" + detail + ")";
            case "write_file" -> "✏️ WriteFile(" + detail + ")";
            case "edit_file" -> "✏️ EditFile(" + detail + ")";
            case "list_dir" -> "📂 ListDir(" + detail + ")";
            case "glob_files" -> "🔍 Glob(" + detail + ")";
            case "grep_code" -> "🔎 Grep(" + detail + ")";
            case "execute_command" -> "⚡ Shell(" + detail + ")";
            case "spawn_agent" -> "🕵️ SubAgent(" + detail + ")";
            case "load_skill" -> "📚 Skill(" + detail + ")";
            case "recall_memory" -> "🧠 RecallMemory(" + detail + ")";
            default -> label + " · " + detail;
        };
    }

    private static String compactTarget(String toolName, String detail) {
        if (detail == null || detail.isBlank()) {
            return "";
        }
        if ("read_file".equals(toolName) || "write_file".equals(toolName) || "edit_file".equals(toolName)) {
            String normalized = detail.replace('\\', '/');
            int slash = normalized.lastIndexOf('/');
            String base = slash >= 0 && slash < normalized.length() - 1
                    ? normalized.substring(slash + 1)
                    : normalized;
            return base.length() > 28 ? base.substring(0, 25) + "..." : base;
        }
        return detail.length() > 28 ? detail.substring(0, 25) + "..." : detail;
    }

    private static String formatMcpLabel(String toolName, int count) {
        String[] parts = toolName.split("__", 3);
        String display = parts.length == 3 ? parts[1] + "." + parts[2] : toolName;
        return count == 1
                ? "🔌 调用 MCP 工具 " + display
                : "🔌 调用 MCP 工具 " + display + " × " + count;
    }

    static String extractKeyParam(String toolName, String argsJson) {
        if (argsJson == null || argsJson.isBlank()) {
            return "";
        }
        try {
            JsonNode node = JSON.readTree(argsJson);
            String value = switch (toolName) {
                case "read_file", "write_file", "edit_file", "list_dir" -> node.path("path").asText("");
                case "glob_files" -> {
                    String pattern = node.path("pattern").asText("");
                    String path = node.path("path").asText("");
                    yield !path.isBlank() && !".".equals(path) ? pattern + " in " + path : pattern;
                }
                case "grep_code" -> {
                    String pattern = node.path("pattern").asText("");
                    String path = node.path("path").asText("");
                    yield !path.isBlank() && !".".equals(path) ? "\"" + pattern + "\" in " + path : "\"" + pattern + "\"";
                }
                case "execute_command" -> node.path("command").asText("");
                case "create_project", "load_skill" -> node.path("name").asText("");
                case "web_search" -> node.path("query").asText("");
                case "web_fetch" -> node.path("url").asText("");
                case "save_memory" -> node.path("fact").asText("");
                case "recall_memory" -> {
                    String q = node.path("query").asText("");
                    yield !q.isBlank() ? q : node.path("id").asText("");
                }
                case "spawn_agent" -> node.path("task").asText("");
                case "revert_turn" -> node.path("snapshot_id").asText("");
                default -> {
                    if (node.isObject() && !node.isEmpty()) {
                        yield compactFirstObjectField(node);
                    }
                    yield "";
                }
            };
            return singleLinePreview(value, 80);
        } catch (Exception e) {
            return singleLinePreview(argsJson, 80);
        }
    }

    private static String compactFirstObjectField(JsonNode node) {
        var fields = node.fields();
        if (!fields.hasNext()) {
            return "";
        }
        var first = fields.next();
        JsonNode v = first.getValue();
        String text = v.isValueNode() ? v.asText("") : v.toString();
        return first.getKey() + "=" + text;
    }

    private static String singleLinePreview(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String normalized = raw.replaceAll("\\s+", " ").trim();
        if (normalized.length() > maxLen) {
            return normalized.substring(0, maxLen - 3) + "...";
        }
        return normalized;
    }

    private static String compactUrl(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        String value = url.trim()
                .replaceFirst("^https?://", "")
                .replaceFirst("/+$", "");
        return value.length() > 80 ? value.substring(0, 77) + "..." : value;
    }
}

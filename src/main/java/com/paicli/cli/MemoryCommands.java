package com.paicli.cli;

import com.paicli.memory.LongTermMemory;
import com.paicli.memory.MemoryEntry;
import com.paicli.memory.MemoryManager;
import java.io.File;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/**
 * `/save` 与 `/memory` 的参数解析和列表输出。
 * 从 {@link Main} 拆出。
 */
final class MemoryCommands {

    private MemoryCommands() {
    }

    static void printStatus(PrintStream ui, MemoryManager memory) {
        ui.println("📋 记忆系统状态：");
        ui.println(memory.getSystemStatus());
        ui.println("   当前项目作用域: " + memory.getCurrentProject());
        ui.println("   /memory list - 查看长期记忆");
        ui.println("   /memory search <关键词> - 搜索当前项目可见长期记忆");
        ui.println("   /memory delete <id> - 删除单条长期记忆");
        ui.println("   /memory clear - 清空长期记忆");
        ui.println("   /save <事实> - 保存项目级长期记忆；/save --global <事实> 保存全局记忆");
        ui.println();
    }

    static void printList(PrintStream ui, MemoryManager memory) {
        List<MemoryEntry> entries = memory.listLongTerm();
        ui.println(formatMemoryEntries("📋 长期记忆列表", entries));
        ui.println();
    }

    static void search(PrintStream ui, MemoryManager memory, String query) {
        if (query == null || query.isBlank()) {
            ui.println("❌ 请提供搜索关键词，例如 /memory search Chrome 登录态\n");
        } else {
            List<MemoryEntry> entries = memory.searchLongTerm(query, 20);
            ui.println(formatMemoryEntries("🔎 长期记忆搜索: " + query, entries));
            ui.println();
        }
    }

    static void delete(PrintStream ui, MemoryManager memory, String id) {
        if (id == null || id.isBlank()) {
            ui.println("❌ 请提供要删除的记忆 id，例如 /memory delete fact-abcd1234\n");
        } else if (memory.deleteLongTerm(id)) {
            ui.println("🗑️ 已删除长期记忆: " + id + "\n");
        } else {
            ui.println("📭 未找到长期记忆: " + id + "\n");
        }
    }

    static void clear(PrintStream ui, MemoryManager memory) {
        memory.clearLongTerm();
        ui.println("🧹 长期记忆已清空\n");
        ui.println();
    }

    static void save(PrintStream ui, MemoryManager memory, String payload) {
        MemorySaveRequest saveRequest = parseMemorySave(payload);
        if (saveRequest.fact().isEmpty()) {
            ui.println("❌ 请提供要保存的内容，例如 /save 这个项目使用Java 17，或 /save --global 默认用中文回答\n");
        } else {
            memory.storeFact(saveRequest.fact(), saveRequest.scope());
            ui.println("💾 已保存到长期记忆(" + saveRequest.scope() + "): " + saveRequest.fact() + "\n");
        }
    }

    static MemorySaveRequest parseMemorySave(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.regionMatches(true, 0, "--global ", 0, 9)) {
            return new MemorySaveRequest(value.substring(9).trim(), "global");
        }
        if (value.equalsIgnoreCase("--global")) {
            return new MemorySaveRequest("", "global");
        }
        if (value.regionMatches(true, 0, "--project ", 0, 10)) {
            return new MemorySaveRequest(value.substring(10).trim(), "project");
        }
        if (value.equalsIgnoreCase("--project")) {
            return new MemorySaveRequest("", "project");
        }
        return new MemorySaveRequest(value, "project");
    }

    static String formatMemoryEntries(String title, List<MemoryEntry> entries) {
        StringBuilder sb = new StringBuilder(title).append("：\n");
        if (entries == null || entries.isEmpty()) {
            return sb.append("📭 没有匹配的长期记忆。").toString();
        }
        for (MemoryEntry entry : entries) {
            String scope = LongTermMemory.scopeOf(entry);
            String project = entry.getMetadata().get("project");
            sb.append("- ")
                    .append(entry.getId())
                    .append(" [").append(scope).append("]");
            if ("project".equals(scope) && project != null && !project.isBlank()) {
                sb.append(" ").append(shortenPath(project));
            }
            sb.append(" · ").append(entry.getTimestamp()).append("\n")
                    .append("  ").append(entry.getContent()).append("\n");
        }
        return sb.toString().trim();
    }

    static String shortenPath(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        try {
            Path p = Path.of(path);
            int count = p.getNameCount();
            if (count <= 3) {
                return path;
            }
            return "..." + File.separator + p.subpath(count - 3, count);
        } catch (Exception e) {
            return path;
        }
    }

    record MemorySaveRequest(String fact, String scope) {
    }
}

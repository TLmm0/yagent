package com.paicli.cli;

import com.paicli.memory.LongTermMemory;
import com.paicli.memory.MemoryEntry;
import com.paicli.memory.MemoryManager;
import java.io.File;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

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
        ui.println("   /save --replace <id> <新内容> - 用新说法更新已有记忆，旧内容留在修订历史里");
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
            ui.println("❌ 请提供要保存的内容，例如 /save 这个项目使用Java 17，或 /save --global 默认用中文回答；"
                    + "更新已有记忆用 /save --replace <id> <新内容>\n");
            return;
        }
        MemoryManager.SaveOutcome outcome = saveRequest.replaces().isEmpty()
                ? memory.storeFact(saveRequest.fact(), saveRequest.scopeOrDefault())
                : memory.replaceFact(saveRequest.replaces(), saveRequest.fact(), saveRequest.scope(), null, null);
        ui.println(outcome.forUser() + "\n");
    }

    /**
     * 开头的 {@code --global} / {@code --project} / {@code --replace <id[,id]>} 顺序不限；
     * 认不出的 {@code --xxx} 当作事实内容的一部分，不吞掉。
     */
    static MemorySaveRequest parseMemorySave(String raw) {
        String rest = raw == null ? "" : raw.trim();
        String scope = null;
        List<String> replaces = List.of();
        while (rest.startsWith("--")) {
            int space = rest.indexOf(' ');
            String flag = (space < 0 ? rest : rest.substring(0, space)).toLowerCase(Locale.ROOT);
            String after = space < 0 ? "" : rest.substring(space + 1).trim();
            if (flag.equals("--global") || flag.equals("--project")) {
                scope = flag.substring(2);
                rest = after;
            } else if (flag.equals("--replace")) {
                int end = after.indexOf(' ');
                replaces = Arrays.stream((end < 0 ? after : after.substring(0, end)).split(","))
                        .map(String::trim)
                        .filter(id -> !id.isEmpty())
                        .toList();
                rest = end < 0 ? "" : after.substring(end + 1).trim();
            } else {
                break;
            }
        }
        return new MemorySaveRequest(rest, scope, replaces);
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
            sb.append(" · ").append(timeLabel(entry)).append("\n")
                    .append("  ").append(entry.getContent()).append("\n");
            List<MemoryEntry.Revision> revisions = entry.getRevisions();
            if (!revisions.isEmpty()) {
                MemoryEntry.Revision last = revisions.get(revisions.size() - 1);
                sb.append("  ↳ 上一版（").append(MemoryEntry.formatDate(last.recordedAt())).append("）: ")
                        .append(last.content());
                if (revisions.size() > 1) {
                    sb.append("（共 ").append(revisions.size()).append(" 个旧版本）");
                }
                sb.append("\n");
            }
        }
        return sb.toString().trim();
    }

    /** 没改过只写创建时间；改过写「更新于 … （创建于 …）」。 */
    static String timeLabel(MemoryEntry entry) {
        String created = MemoryEntry.formatDateTime(entry.getTimestamp());
        if (!entry.wasUpdated()) {
            return created;
        }
        return "更新于 " + MemoryEntry.formatDateTime(entry.getUpdatedAt()) + "（创建于 " + created + "）";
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

    /**
     * @param scope    {@code --global} / {@code --project} 给了才有值；更新时没给就沿用旧条目的
     * @param replaces {@code --replace} 后面的 id，空列表表示新增
     */
    record MemorySaveRequest(String fact, String scope, List<String> replaces) {
        String scopeOrDefault() {
            return scope == null ? "project" : scope;
        }
    }
}

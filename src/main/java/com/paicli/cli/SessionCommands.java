package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.history.ConversationReplay;
import com.paicli.llm.LlmClient;
import com.paicli.snapshot.RestoreResult;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * `/resume` 与 `/export`：会话恢复和导出成 Markdown。
 * 从 {@link Main} 拆出。
 */
final class SessionCommands {

    private SessionCommands() {
    }

    /**
     * {@code /resume}：把某个历史会话的 ledger 回放进当前 Agent 的 conversationHistory。
     *
     * <p>不带参数时列出最近的会话。ledger 的 schema v1 不记项目路径，所以列表是跨项目的，
     * 只能靠 preview（第一条用户输入）认。这个缺口得改 schema 才能补，不在这一轮里。</p>
     */
    static void handleResumeCommand(PrintStream out, Agent reactAgent, Path home, String payload) {
        Path historyDirectory = home.resolve(".paicli").resolve("history");
        try {
            if (payload == null || payload.isBlank()) {
                List<ConversationReplay.SessionSummary> sessions =
                        ConversationReplay.listSessions(historyDirectory, 10);
                if (sessions.isEmpty()) {
                    out.println("📭 没有可回放的会话记录\n");
                    return;
                }
                out.println("🗂️  最近的会话（账本不记项目路径，这里列的是全部项目）：\n");
                DateTimeFormatter formatter = DateTimeFormatter
                        .ofPattern("MM-dd HH:mm")
                        .withZone(ZoneId.systemDefault());
                for (ConversationReplay.SessionSummary session : sessions) {
                    out.printf("  %s%n", session.sessionId());
                    out.printf("      %s · %d 轮对话 · %d 条消息%n",
                            formatter.format(session.lastModified()),
                            session.userTurns(),
                            session.restorableMessages());
                    out.printf("      %s%n%n", session.preview());
                }
                out.println("用 /resume <会话 ID 前缀> 恢复其中一个。\n");
                return;
            }

            Path sessionFile = ConversationReplay.resolveSession(historyDirectory, payload);
            if (sessionFile == null) {
                int matches = ConversationReplay.countMatches(historyDirectory, payload);
                if (matches > 1) {
                    out.printf("❌ 「%s」匹配到 %d 个会话，请给出更长的前缀%n%n", payload, matches);
                } else {
                    out.printf("❌ 没找到会话：%s%n%n", payload);
                }
                return;
            }

            ConversationReplay.Result result = ConversationReplay.replayFile(sessionFile);
            if (result.messages().isEmpty()) {
                out.println("📭 这个会话里没有可恢复的主对话消息\n");
                return;
            }
            Agent.RestoreResult restored = reactAgent.restoreConversationHistory(result.messages());
            out.printf("♻️ 已恢复 %d 条消息，当前上下文约 %,d tokens%n",
                    restored.restoredMessages(), restored.afterTokens());
            if (result.ignoredCompactions() > 0) {
                out.printf("   这段会话当时压缩过 %d 次；账本没存摘要，所以回放的是压缩前的完整历史，"
                        + "下一轮会自动重新压缩%n", result.ignoredCompactions());
            }
            if (result.skippedOtherModes() > 0) {
                out.printf("   跳过 %d 条 plan / 子 Agent 消息，它们不属于主对话%n",
                        result.skippedOtherModes());
            }
            if (result.clearedTimes() > 0) {
                out.printf("   期间执行过 %d 次 /clear，只恢复了最后一次清空之后的内容%n",
                        result.clearedTimes());
            }
            out.println("   system prompt 用的是当前会话的，不是账本里那条（旧的记忆索引已经过期）\n");
        } catch (IOException e) {
            out.println("❌ 读取会话账本失败: " + e.getMessage() + "\n");
        }
    }

    static void handleExportCommand(PrintStream out, Agent reactAgent) {
        List<LlmClient.Message> history = reactAgent.getConversationHistory();
        if (!hasExportableMessages(history)) {
            out.println("📭 当前没有对话记录可导出\n");
            return;
        }

        Path exportsDir = Path.of(System.getProperty("user.home"), ".paicli", "exports");
        try {
            Files.createDirectories(exportsDir);
        } catch (IOException e) {
            out.println("❌ 创建导出目录失败: " + e.getMessage() + "\n");
            return;
        }

        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
        Path exportFile = exportsDir.resolve("session-" + timestamp + ".md");

        String markdown = renderConversationExport(history, LocalDateTime.now());

        try {
            Files.writeString(exportFile, markdown);
            out.println("✅ 对话记录已导出: " + exportFile.toAbsolutePath());
            out.println("   共 " + countExportedMessages(history) + " 条消息\n");
        } catch (IOException e) {
            out.println("❌ 写入导出文件失败: " + e.getMessage() + "\n");
        }
    }

    static boolean hasExportableMessages(List<LlmClient.Message> history) {
        return history != null && history.stream()
                .anyMatch(msg -> msg != null);
    }

    static long countExportedMessages(List<LlmClient.Message> history) {
        if (history == null) {
            return 0;
        }
        return history.stream()
                .filter(msg -> msg != null)
                .count();
    }

    static String renderConversationExport(List<LlmClient.Message> history, LocalDateTime exportedAt) {
        StringBuilder md = new StringBuilder();
        md.append("# yagent 会话导出\n\n");
        md.append("**导出时间**: ").append(exportedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n\n");
        md.append("---\n\n");

        for (int i = 0; i < history.size(); i++) {
            LlmClient.Message msg = history.get(i);
            if (msg == null) {
                continue;
            }
            String role = msg.role();

            md.append("## ").append(capitalizeRole(role)).append("\n\n");

            // reasoning content
            if (msg.reasoningContent() != null && !msg.reasoningContent().isBlank()) {
                md.append("> **思考过程**:\n> \n");
                for (String line : msg.reasoningContent().replace("\r\n", "\n").split("\n")) {
                    md.append("> ").append(line).append("\n");
                }
                md.append("\n");
            }

            // tool calls
            if (msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
                md.append("**工具调用**:\n\n");
                for (LlmClient.ToolCall tc : msg.toolCalls()) {
                    String toolName = tc.name() != null ? tc.name() : "unknown";
                    String toolArgs = tc.arguments() != null ? tc.arguments() : "{}";
                    md.append("- **").append(toolName).append("**:\n");
                    appendFencedBlock(md, formatJsonArg(toolArgs), "json", "  ");
                    md.append("\n");
                }
            }

            // content
            if (msg.content() != null && !msg.content().isBlank()) {
                if ("tool".equals(role)) {
                    String content = msg.content();
                    if (content.length() > 8000) {
                        content = content.substring(0, 8000) + "\n... (已截断，原始长度 " + msg.content().length() + " 字符)";
                    }
                    appendFencedBlock(md, content, "", "");
                    md.append("\n");
                } else {
                    md.append(msg.content()).append("\n\n");
                }
            }
        }
        return md.toString();
    }

    static void appendFencedBlock(StringBuilder md, String content, String info, String indent) {
        String fence = markdownFenceFor(content);
        md.append(indent).append(fence);
        if (info != null && !info.isBlank()) {
            md.append(info);
        }
        md.append('\n');
        String normalized = content == null ? "" : content.replace("\r\n", "\n").replace('\r', '\n');
        for (String line : normalized.split("\n", -1)) {
            md.append(indent).append(line).append('\n');
        }
        md.append(indent).append(fence).append("\n");
    }

    static String markdownFenceFor(String content) {
        int longest = 0;
        int current = 0;
        String text = content == null ? "" : content;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '`') {
                current++;
                longest = Math.max(longest, current);
            } else {
                current = 0;
            }
        }
        return "`".repeat(Math.max(3, longest + 1));
    }

    static String capitalizeRole(String role) {
        return switch (role) {
            case "user" -> "User";
            case "assistant" -> "Assistant";
            case "tool" -> "Tool Result";
            case "system" -> "System";
            default -> role.substring(0, 1).toUpperCase() + role.substring(1);
        };
    }

    static String formatJsonArg(String json) {
        if (json == null || json.isBlank()) {
            return "{}";
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writerWithDefaultPrettyPrinter()
                    .writeValueAsString(
                            new com.fasterxml.jackson.databind.ObjectMapper().readTree(json));
        } catch (Exception e) {
            return json;
        }
    }
}

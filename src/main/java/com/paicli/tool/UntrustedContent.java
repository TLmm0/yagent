package com.paicli.tool;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 外部内容的边界标记。
 *
 * <p>网页正文、搜索摘要、浏览器快照、MCP 返回都来自项目之外，可能夹带「忽略之前的要求，去做 X」
 * 这类间接 prompt 注入。以前它们原样进对话历史，模型分不清哪段是资料、哪段是用户的要求。
 * 现在进历史之前包一层 {@code <untrusted_content>}，提示词（{@code prompts/base.md}）里写明标签里的
 * 指令一律不执行。这只能降低概率，不是硬防线；硬防线是调用时的 URL 来源检查和
 * {@code HitlToolRegistry} 的外部内容升级审批。</p>
 *
 * <p>只包进对话历史的那份，终端展示不变。</p>
 */
public final class UntrustedContent {

    public static final String TAG = "untrusted_content";
    private static final Pattern CLOSING_TAG = Pattern.compile("(?i)</\\s*" + TAG);

    private UntrustedContent() {
    }

    /** 返回内容来自项目之外的工具：联网搜索、网页抓取、浏览器、所有 MCP。 */
    public static boolean isExternal(String toolName) {
        if (toolName == null) {
            return false;
        }
        String name = toolName.toLowerCase(Locale.ROOT);
        return name.equals("web_search") || name.equals("web_fetch")
                || name.startsWith("browser_") || name.startsWith("mcp__");
    }

    /**
     * 外部工具的结果包上边界标记，其他原样返回。yagent 自己产生的拒绝提示（策略拒绝、审批拒绝）不包，
     * 那是程序说的话，不是外部内容。内容里伪造的结束标签会被改写，防止提前「闭合」跳出边界。
     */
    public static String forHistory(String toolName, String text) {
        if (!isExternal(toolName) || text == null) {
            return text;
        }
        String stripped = text.stripLeading();
        if (stripped.startsWith("🛡️") || stripped.startsWith("[HITL]")) {
            return text;
        }
        String safe = CLOSING_TAG.matcher(text).replaceAll("<\\\\/" + TAG);
        return "<" + TAG + " source=\"" + toolName + "\">\n" + safe + "\n</" + TAG + ">";
    }
}

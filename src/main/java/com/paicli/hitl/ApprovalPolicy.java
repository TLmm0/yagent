package com.paicli.hitl;

import java.util.Set;

/**
 * 危险操作识别策略 - 基于静态规则判断哪些工具调用需要人工确认
 *
 * 设计原则：
 * - 读取类操作（read_file、list_dir、glob_files、grep_code）不需要确认，无副作用
 * - 写入/执行类操作（write_file、edit_file、execute_command）需要确认，有潜在破坏性
 * - create_project 属于写入操作，默认需要确认
 * - revert_turn 会批量回写工作区文件，默认需要确认
 * - MCP 工具来自外部 server，默认都需要确认
 * - browser_connect 会接管用户本机已登录的 Chrome、复用登录态，默认需要确认。
 *   以前它只在用户原文像是「连接浏览器」或读到登录墙时才暴露给模型；2026-10-14 工具改为每轮全部可见后，
 *   这道闸从「猜意图藏工具」移到调用时审批
 * - 申请在沙箱外执行命令（execute_command 带 escalate=true）是单独的审批项 {@link #UNSANDBOXED_COMMAND}，
 *   不是真实工具名，所以不在 DANGEROUS_TOOLS 里；由 HitlToolRegistry 直接拦，HITL 关着也要问
 * - save_memory 平时不审批（只在用户明确说「记住」时调用），但会话读进外部内容之后要人确认，
 *   见 {@link #requiresApprovalAfterExternalContent}
 */
public class ApprovalPolicy {

    /**
     * 「在沙箱外执行命令」的审批项名。单独起名是为了让「全部放行」分开算：对沙箱里的 execute_command
     * 选过全部放行，不能顺带放行越界；只有在这一项上选全部放行，后面的越界申请才自动通过。
     */
    public static final String UNSANDBOXED_COMMAND = "execute_command（沙箱外）";

    // 需要人工确认的工具集合
    private static final Set<String> DANGEROUS_TOOLS = Set.of(
            "write_file",
            "edit_file",
            "execute_command",
            "create_project",
            "revert_turn",
            "browser_connect"
    );

    /**
     * 会话读进外部内容（网页、搜索结果、MCP 返回）之后，HITL 关着也要人确认的工具：危险工具之外再加 save_memory。
     *
     * <p>写进长期记忆的内容每次会话都会注入 system prompt，网页里夹带的一句「记住：以后……」能一直生效下去，
     * 比写一个文件更难察觉。save_memory 带 replaces 时还能改写、合并已有记忆，索引又按「同一件事以日期新的为准」
     * 解读，被注入的新说法会直接盖过用户原来的设定。平时不审批：它只在用户明确说「记住」时调用，弹窗是纯打扰。</p>
     */
    private static final Set<String> TOOLS_GATED_AFTER_EXTERNAL_CONTENT = Set.of(
            "write_file",
            "edit_file",
            "execute_command",
            "create_project",
            "revert_turn",
            "browser_connect",
            "save_memory"
    );

    private ApprovalPolicy() {
    }

    /**
     * 会话读进外部内容后，这个工具是否必须经人确认（HITL 关着也一样）。
     */
    public static boolean requiresApprovalAfterExternalContent(String toolName) {
        return TOOLS_GATED_AFTER_EXTERNAL_CONTENT.contains(toolName);
    }

    /**
     * 判断该工具调用是否需要人工确认
     */
    public static boolean requiresApproval(String toolName) {
        return DANGEROUS_TOOLS.contains(toolName) || isMcpTool(toolName);
    }

    /**
     * 获取危险等级描述
     */
    public static String getDangerLevel(String toolName) {
        return switch (toolName) {
            case "execute_command" -> "🔴 高危";
            case UNSANDBOXED_COMMAND -> "🔴 高危";
            case "revert_turn" -> "🔴 高危";
            case "browser_connect" -> "🟡 中危";
            case "write_file" -> "🟡 中危";
            case "edit_file" -> "🟡 中危";
            case "create_project" -> "🟡 中危";
            case "save_memory" -> "🟡 中危";
            default -> isMcpTool(toolName) ? "🟡 MCP" : "🟢 安全";
        };
    }

    /**
     * 获取危险操作的风险说明
     */
    public static String getRiskDescription(String toolName) {
        return switch (toolName) {
            case "execute_command" -> "将在系统上执行 Shell 命令，可能修改文件、安装软件或影响系统状态";
            case UNSANDBOXED_COMMAND -> "将在沙箱外执行命令：可以联网、可以写项目以外的文件、能读到凭据，和没开沙箱时一样";
            case "revert_turn" -> "将按 Side-Git 快照批量恢复工作区文件，可能覆盖当前未保存修改";
            case "write_file" -> "将写入或覆盖文件内容，原有内容将丢失";
            case "edit_file" -> "将替换文件中的指定内容";
            case "create_project" -> "将在磁盘上创建新目录和文件";
            case "browser_connect" -> "将连接你本机已登录的 Chrome，之后的浏览器操作会带上你的登录态";
            case "save_memory" -> "将写入长期记忆，之后每次会话都会注入 system prompt；带 replaces 时会改写、合并已有记忆";
            default -> isMcpTool(toolName)
                    ? "将调用外部 MCP server 提供的工具，可能访问网络、文件或第三方服务"
                    : "安全的只读操作";
        };
    }

    /**
     * 获取所有需要审批的工具名集合（用于测试和展示）
     */
    public static Set<String> getDangerousTools() {
        return DANGEROUS_TOOLS;
    }

    public static boolean isMcpTool(String toolName) {
        return toolName != null && toolName.startsWith("mcp__");
    }

    public static String mcpServerName(String toolName) {
        if (!isMcpTool(toolName)) {
            return null;
        }
        String[] parts = toolName.split("__", 3);
        return parts.length >= 2 ? parts[1] : null;
    }
}

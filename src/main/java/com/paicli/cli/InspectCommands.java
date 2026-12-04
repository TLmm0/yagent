package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.browser.BrowserAuditMetadata;
import com.paicli.hitl.ApprovalPolicy;
import com.paicli.hook.HookConfig;
import com.paicli.hook.HookDefinition;
import com.paicli.hook.HookEvent;
import com.paicli.hook.HookRunner;
import com.paicli.policy.AuditLog;
import com.paicli.snapshot.RestoreResult;
import com.paicli.snapshot.SnapshotService;
import com.paicli.snapshot.TurnSnapshot;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/**
 * `/policy`、`/audit`、`/snapshot`、`/restore` 和 MCP 命令结果的输出。
 * 从 {@link Main} 拆出。
 */
final class InspectCommands {

    private InspectCommands() {
    }

    static void printPolicyStatus(PrintStream out, Agent reactAgent) {
        out.println("🛡️ 安全策略状态：");
        out.println("   项目根: " + reactAgent.getToolRegistry().getProjectPath());
        out.println("   危险工具: " + String.join(", ", ApprovalPolicy.getDangerousTools()) + "，以及所有 mcp__ 前缀工具");
        out.println("   路径围栏: 强制限定在项目根之内（read_file / write_file / edit_file / list_dir / create_project）");
        out.println("   命令黑名单: sudo / rm -rf 全盘 / mkfs / dd of=/dev / fork bomb / curl|sh / find / / chmod 777 / / shutdown");
        for (String line : reactAgent.getToolRegistry().getCommandSandbox()
                .statusLines(Path.of(reactAgent.getToolRegistry().getProjectPath()))) {
            out.println("   " + line);
        }
        out.println("   写入文件上限: 5MB");
        out.println("   命令执行上限: 60 秒，输出 8KB（截断）");
        out.println("   审计目录: " + reactAgent.getToolRegistry().getAuditLog().getAuditDir());
        out.println();
    }

    /** /hooks：启动时加载的 hook 快照，按事件分组列出。 */
    static void printHooks(PrintStream out, HookRunner hooks) {
        HookConfig config = hooks.config();
        out.println("🪝 Hook（启动时读取 ~/.paicli/hooks.json 和 .paicli/hooks.json，改了要重启 yagent 才生效）：");
        if (HookRunner.switchedOff()) {
            out.println("   当前已用 -D" + HookRunner.SWITCH_PROPERTY + "=off 整体关闭，下面的 hook 都不会执行");
        }
        if (config.isEmpty()) {
            out.println("   没有配置任何 hook");
        }
        for (HookEvent event : HookEvent.values()) {
            List<HookDefinition> definitions = config.forEvent(event);
            if (definitions.isEmpty()) {
                continue;
            }
            out.println("   " + event.configName() + "：");
            for (HookDefinition definition : definitions) {
                String matcher = !event.usesMatcher() ? ""
                        : definition.matchesEverything() ? "全部  " : "matcher=" + definition.matcher() + "  ";
                out.println("     - " + matcher + definition.command()
                        + "  （" + definition.scope().label() + "，超时 " + definition.timeoutSeconds() + " 秒）");
            }
        }
        for (String warning : config.warnings()) {
            out.println("   ⚠️ " + warning);
        }
        out.println("   规则：退出码 2 = 拦截（stderr 是原因），其他非 0 = 只警告；PreToolUse 只能拦，不能替你通过审批；"
                + "Stop 每次最多让模型继续 " + HookRunner.stopContinuationLimit() + " 次");
        out.println();
    }

    static void printMcpCommandResult(PrintStream out, String result) {
        out.println(result);
        out.println();
    }

    static void printAuditTail(PrintStream out, Agent reactAgent, String payload) {
        int requested = parseAuditCount(payload, 10);
        List<AuditLog.AuditEntry> entries = reactAgent.getToolRegistry().getAuditLog().readRecent(requested);
        if (entries.isEmpty()) {
            out.println("📭 今日尚无审计记录\n");
            return;
        }
        out.println("📋 最近 " + entries.size() + " 条危险工具审计：");
        for (AuditLog.AuditEntry entry : entries) {
            out.printf("   [%s] %s %s (%dms, approver=%s)%n",
                    entry.outcome().toUpperCase(),
                    entry.timestamp(),
                    entry.tool(),
                    entry.durationMs(),
                    entry.approver());
            if (entry.reason() != null && !entry.reason().isBlank()) {
                out.println("        原因: " + entry.reason());
            }
            BrowserAuditMetadata metadata = entry.metadata();
            if (metadata != null) {
                out.println("        浏览器: mode=" + metadata.browserMode()
                        + ", sensitive=" + metadata.sensitive()
                        + (metadata.targetUrl() == null ? "" : ", url=" + metadata.targetUrl()));
            }
        }
        out.println();
    }

    static void printSnapshotCommand(PrintStream out, SnapshotService snapshotService, String payload) {
        String normalized = payload == null || payload.isBlank() ? "list" : payload.trim().toLowerCase();
        if ("status".equals(normalized)) {
            out.println(snapshotService.status());
            out.println();
            return;
        }
        if ("clean".equals(normalized)) {
            out.println(snapshotService.clean());
            out.println();
            return;
        }
        if (!"list".equals(normalized)) {
            out.println("""
                    ❌ 未知 /snapshot 子命令: %s
                    可用命令：
                      /snapshot
                      /snapshot status
                      /snapshot clean
                      /restore <N>
                    """.formatted(payload).trim());
            out.println();
            return;
        }
        try {
            List<TurnSnapshot> snapshots = snapshotService.listSnapshots(20);
            if (snapshots.isEmpty()) {
                out.println("📭 暂无 Side-Git 快照\n");
                return;
            }
            out.println("📸 最近 " + snapshots.size() + " 条 Side-Git 快照：");
            int preTurnIndex = 0;
            for (TurnSnapshot snapshot : snapshots) {
                String restoreHint = "";
                if ("pre-turn".equals(snapshot.phase().label())) {
                    preTurnIndex++;
                    restoreHint = "  /restore " + preTurnIndex;
                }
                out.printf("   %s %-11s %-18s %s%s%n",
                        snapshot.shortCommitId(),
                        snapshot.phase().label(),
                        snapshot.turnId(),
                        snapshot.createdAt(),
                        restoreHint);
            }
            out.println();
        } catch (Exception e) {
            out.println("❌ 读取快照失败: " + e.getMessage() + "\n");
        }
    }

    static void printRestoreCommand(PrintStream out, SnapshotService snapshotService, String payload) {
        int offset = parseAuditCount(payload, 1);
        try {
            RestoreResult result = snapshotService.restorePreTurn(offset);
            out.println(result.formatForCli());
            out.println();
        } catch (Exception e) {
            out.println("❌ 恢复快照失败: " + e.getMessage() + "\n");
        }
    }

    static int parseAuditCount(String payload, int defaultN) {
        if (payload == null || payload.isBlank()) return defaultN;
        try {
            int n = Integer.parseInt(payload.trim());
            return Math.max(1, Math.min(n, 100));
        } catch (NumberFormatException e) {
            return defaultN;
        }
    }
}

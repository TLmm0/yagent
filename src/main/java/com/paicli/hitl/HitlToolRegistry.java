package com.paicli.hitl;

import com.paicli.browser.BrowserCheckResult;
import com.paicli.policy.AuditLog;
import com.paicli.policy.CommandSandbox;
import com.paicli.tool.ToolOutput;
import com.paicli.tool.ToolRegistry;
import com.paicli.tool.UntrustedContent;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * HITL 工具注册表 - 在危险工具调用前插入人工审批
 *
 * 继承自 ToolRegistry，覆写 executeToolOutput 方法，在执行危险操作之前
 * 通过 HitlHandler 向用户请求审批。
 *
 * 如果 HITL 未启用，行为与父类完全相同，无额外开销。
 *
 * HITL 拒绝 / 跳过路径会写一行 audit（approver=hitl），HITL 通过后由父类 ToolRegistry 写
 * allow / policy-deny / error，HITL 审批与策略拦截共用同一份 ~/.paicli/audit/ 文件。
 *
 * 弹审批前先做策略预检（{@link ToolRegistry#precheckPolicy}）：PathGuard / CommandGuard 注定会拒的调用
 * 直接返回策略拒绝（approver=policy），不让用户白点一次「同意」。
 *
 * <p>外部内容升级审批：HITL 默认关闭，但会话一旦读进了外部内容（联网搜索、网页抓取、浏览器、MCP 返回），
 * 之后的写文件 / 执行命令 / 回滚 / 连接已登录浏览器即使 HITL 关着也要人确认。间接 prompt 注入的载体
 * 就是这些内容，最常见的后果是让模型写文件或跑命令；而 nc、拆开拼 URL 的脚本、点击链接这些出口
 * 靠检查命令字符串堵不全，只能在「动手」这一步让人看一眼。平时纯本地工作不受影响。
 * 写长期记忆（save_memory）同样升级，而且 HITL 开着也要问——它平时不在审批范围里，
 * 写进去的内容却会注入以后每一次会话的 system prompt。
 * 外部内容进了对话历史就一直在，所以标记持续到 /clear（{@link #onConversationCleared()}）。</p>
 *
 * <p>申请在沙箱外执行命令（execute_command 带 escalate=true）：不管 HITL 开没开都要人确认，审批项单独叫
 * {@link ApprovalPolicy#UNSANDBOXED_COMMAND}。之前对 execute_command 选过「全部放行」不算数——那是对沙箱里的命令
 * 放的行，不该顺带让模型一句话就绕开沙箱；只有在这类审批上选「全部放行」，后面的申请才自动通过。</p>
 */
public class HitlToolRegistry extends ToolRegistry {

    private final HitlHandler hitlHandler;
    /** 第一次读进外部内容的工具名；null 表示本会话还没有外部内容。 */
    private final AtomicReference<String> externalContentSource = new AtomicReference<>();

    public HitlToolRegistry(HitlHandler hitlHandler) {
        super();
        this.hitlHandler = hitlHandler;
    }

    @Override
    public ToolOutput executeToolOutput(String name, String argumentsJson) {
        ToolOutput output = executeWithApproval(name, argumentsJson);
        if (output != null && output.successful() && UntrustedContent.isExternal(name)) {
            externalContentSource.compareAndSet(null, name);
        }
        return output;
    }

    private ToolOutput executeWithApproval(String name, String argumentsJson) {
        if ("execute_command".equals(name) && getCommandSandbox().active()
                && CommandSandbox.requestsEscalation(argumentsJson)) {
            return executeOutsideSandboxAfterApproval(name, argumentsJson);
        }
        String taint = externalContentSource.get();
        // HITL 关着时危险工具在这里升级；save_memory 平时不在审批范围里，HITL 开着也得在这里拦
        if (taint != null && ApprovalPolicy.requiresApprovalAfterExternalContent(name)
                && (!hitlHandler.isEnabled() || !ApprovalPolicy.requiresApproval(name))) {
            if (hitlHandler.isApprovedAllByTool(name)) {
                return super.executeToolOutput(name, argumentsJson);
            }
            return executeAfterExplicitApproval(name, argumentsJson, null,
                    "本会话已读入外部内容（" + taint + "），其中可能夹带指令；这类操作仍需确认");
        }
        // HITL 未启用或该工具不需要审批，直接执行
        if (!hitlHandler.isEnabled() || !ApprovalPolicy.requiresApproval(name)) {
            return super.executeToolOutput(name, argumentsJson);
        }
        BrowserCheckResult browserCheck = checkBrowserTool(name, argumentsJson, true);
        if (browserCheck.blocked()) {
            return super.executeToolOutput(name, argumentsJson);
        }
        if (browserCheck.requiresPerCallApproval()) {
            return executeAfterExplicitApproval(name, argumentsJson, browserCheck.sensitiveNotice(), null);
        }
        String mcpServer = ApprovalPolicy.mcpServerName(name);
        if (hitlHandler.isApprovedAllByTool(name) || hitlHandler.isApprovedAllByServer(mcpServer)) {
            return super.executeToolOutput(name, argumentsJson);
        }

        return executeAfterExplicitApproval(name, argumentsJson, null, null);
    }

    private ToolOutput executeAfterExplicitApproval(String name, String argumentsJson, String sensitiveNotice,
                                                    String externalContentNotice) {
        // 注定会被策略拒绝的调用不弹审批框。执行时父类还会再查一次，查的是审批后（可能被 [m] 改过）的最终参数。
        ToolOutput policyDenied = precheckPolicy(name, argumentsJson);
        if (policyDenied != null) {
            return policyDenied;
        }
        long start = System.nanoTime();
        ApprovalRequest request = ApprovalRequest.of(
                name, argumentsJson, null, null, sensitiveNotice, externalContentNotice);
        ApprovalResult result = hitlHandler.requestApproval(request);

        if (result.isRejected()) {
            String reason = result.reason() != null && !result.reason().isBlank()
                    ? result.reason()
                    : "用户拒绝了此操作";
            getAuditLog().record(AuditLog.AuditEntry.denyByHitl(
                    name, argumentsJson, reason, elapsedMillis(start)));
            return ToolOutput.failure("[HITL] 操作已被拒绝：" + reason);
        }

        if (result.isSkipped()) {
            getAuditLog().record(AuditLog.AuditEntry.denyByHitl(
                    name, argumentsJson, "用户跳过", elapsedMillis(start)));
            return ToolOutput.failure("[HITL] 操作已被跳过");
        }

        // 批准（含修改参数）- 使用 effectiveArguments 获取最终参数；父类执行路径会负责 allow audit
        String effectiveArgs = result.effectiveArguments(argumentsJson);
        return super.executeToolOutput(name, effectiveArgs);
    }

    /**
     * 申请在沙箱外执行命令。HITL 关着也要问，审批框里带上模型写的理由，读过外部内容时一并提醒。
     * 批准后才把「已批准越界」的状态交给父类；用户在 [m] 里去掉 escalate 的话，命令照样在沙箱里跑。
     */
    private ToolOutput executeOutsideSandboxAfterApproval(String name, String argumentsJson) {
        ToolOutput policyDenied = precheckPolicy(name, argumentsJson);
        if (policyDenied != null) {
            return policyDenied;
        }
        if (hitlHandler.isApprovedAllByTool(ApprovalPolicy.UNSANDBOXED_COMMAND)) {
            return runWithSandboxEscalationApproved(() -> super.executeToolOutput(name, argumentsJson));
        }
        String taint = externalContentSource.get();
        String externalContentNotice = taint == null ? null
                : "本会话已读入外部内容（" + taint + "），其中可能夹带指令";
        long start = System.nanoTime();
        ApprovalRequest request = ApprovalRequest.of(ApprovalPolicy.UNSANDBOXED_COMMAND, argumentsJson,
                CommandSandbox.escalationReason(argumentsJson), null, null, externalContentNotice);
        ApprovalResult result = hitlHandler.requestApproval(request);

        if (result.isRejected()) {
            String reason = result.reason() != null && !result.reason().isBlank()
                    ? result.reason()
                    : "用户拒绝在沙箱外执行";
            getAuditLog().record(AuditLog.AuditEntry.denyByHitl(
                    name, argumentsJson, reason, elapsedMillis(start)));
            return ToolOutput.failure("[HITL] 沙箱外执行已被拒绝：" + reason + "。请改用沙箱内能完成的做法");
        }
        if (result.isSkipped()) {
            getAuditLog().record(AuditLog.AuditEntry.denyByHitl(
                    name, argumentsJson, "用户跳过", elapsedMillis(start)));
            return ToolOutput.failure("[HITL] 沙箱外执行已被跳过");
        }
        String effectiveArgs = result.effectiveArguments(argumentsJson);
        return runWithSandboxEscalationApproved(() -> super.executeToolOutput(name, effectiveArgs));
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    public HitlHandler getHitlHandler() {
        return hitlHandler;
    }

    /** 本会话读进外部内容的第一个工具名；没有则为 null。 */
    public String externalContentSource() {
        return externalContentSource.get();
    }

    /** /clear 清空对话历史时一起清掉：外部内容已经不在上下文里了。CLI 和 TUI 都经 Agent.clearHistory() 走到这里。 */
    @Override
    public void onConversationCleared() {
        externalContentSource.set(null);
    }
}

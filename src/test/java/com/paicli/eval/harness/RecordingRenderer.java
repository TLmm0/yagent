package com.paicli.eval.harness;

import com.paicli.hitl.ApprovalRequest;
import com.paicli.hitl.ApprovalResult;
import com.paicli.llm.LlmClient;
import com.paicli.render.Renderer;
import com.paicli.render.StatusInfo;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 丢弃流式输出，但**留下状态栏推送**。
 *
 * <p>这是第二层指标的全部取数口，而且它本来就在那儿：
 * {@code AgentBudget} 一直在累计 input / output / cached token，
 * {@code Agent.pushStatus()} 每轮把它们连同预估成本、耗时、上下文占用
 * 一起推给 {@code Renderer.updateStatus}。之前这个实现把它整个扔掉了，
 * 所以看起来「要拿 token 就得改 production」——其实只需要接住。</p>
 *
 * <p>累计量（token、成本、耗时）取<b>最后一次</b>推送：它们单调增长，最后一次就是总量。
 * 上下文占用取<b>最大值</b>：它会随压缩回落，中间的峰值才是「这一轮最挤的时候有多挤」，
 * 也才是压缩阈值该不该调的依据。</p>
 *
 * <p>{@code promptApproval} 直接放行：评测用的是裸 {@code ToolRegistry}，
 * 没有 HITL 包装，正常路径下不会走到这里；真走到了也不该把 run 卡死。</p>
 */
final class RecordingRenderer implements Renderer {

    private static final PrintStream SINK = new PrintStream(OutputStream.nullOutputStream(),
            true, StandardCharsets.UTF_8);

    private volatile StatusInfo last;
    private volatile long contextPeakTokens;
    private volatile long contextWindow;

    /** 累计量的最终快照；一次 updateStatus 都没收到时返回 null。 */
    StatusInfo lastStatus() {
        return last;
    }

    /** 这一轮上下文占用的峰值（压缩会让它回落，所以不能取最后一次）。 */
    long contextPeakTokens() {
        return contextPeakTokens;
    }

    long contextWindow() {
        return contextWindow;
    }

    @Override
    public void updateStatus(StatusInfo status) {
        if (status == null) {
            return;
        }
        this.last = status;
        // StatusInfo 这个字段名叫 totalTokens，装的其实是 estimateCurrentContextTokens()，
        // 也就是当前上下文占用，不是 input+output 累计。见 StatusInfo.tokens 的参数顺序。
        if (status.totalTokens() > contextPeakTokens) {
            this.contextPeakTokens = status.totalTokens();
        }
        if (status.contextWindow() > contextWindow) {
            this.contextWindow = status.contextWindow();
        }
    }

    @Override
    public void start() {
    }

    @Override
    public void close() {
    }

    @Override
    public PrintStream stream() {
        return SINK;
    }

    @Override
    public void appendToolCalls(List<LlmClient.ToolCall> toolCalls) {
    }

    @Override
    public void appendDiff(String filePath, String before, String after) {
    }

    @Override
    public ApprovalResult promptApproval(ApprovalRequest request) {
        return ApprovalResult.approve();
    }

    @Override
    public int openPalette(String title, List<String> items) {
        return -1;
    }
}

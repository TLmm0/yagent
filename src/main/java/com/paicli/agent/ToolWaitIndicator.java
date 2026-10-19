package com.paicli.agent;

import com.paicli.render.Renderer;
import com.paicli.tool.ToolRegistry.ToolExecutionResult;
import com.paicli.tool.ToolRegistry.ToolInvocation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * 一批工具执行期间的等待提示：「Running web_search ×2, web_fetch」+ 转圈 + 已等秒数，跑完一个就从 label 里去掉一个。
 *
 * <p>为什么要有：模型发出工具调用后思考区就收起了，工具返回之前屏幕上什么都不动。
 * 2026-10-14 搜索 MCP 间歇性卡满 60 秒、子 Agent 一次无声卡了 3 分钟，用户看到的都只是「输出停了」，
 * 分不清是在等工具、等模型，还是程序挂了。</p>
 *
 * <p>{@link #finished} 在执行工具的线程上被回调，并行时会并发进来，所以整个类按实例加锁。</p>
 */
final class ToolWaitIndicator implements AutoCloseable {

    private final Renderer renderer;
    private final List<String> pending;
    private boolean closed;

    private ToolWaitIndicator(Renderer renderer, List<String> pending) {
        this.renderer = renderer;
        this.pending = pending;
    }

    static ToolWaitIndicator start(Renderer renderer, List<ToolInvocation> invocations) {
        List<String> names = new ArrayList<>();
        for (ToolInvocation invocation : invocations) {
            names.add(invocation.name());
        }
        ToolWaitIndicator indicator = new ToolWaitIndicator(renderer, names);
        renderer.beginToolWait(label(names));
        return indicator;
    }

    synchronized void finished(ToolExecutionResult result) {
        if (closed || result == null || !pending.remove(result.name()) || pending.isEmpty()) {
            return;
        }
        renderer.updateToolWait(label(pending));
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        renderer.endToolWait();
    }

    /** 同名工具合并成「×N」，保持首次出现的顺序；MCP 工具显示成 server/tool。 */
    static String label(List<String> toolNames) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String name : toolNames) {
            counts.merge(displayName(name), 1, Integer::sum);
        }
        StringJoiner joiner = new StringJoiner(", ", "Running ", "");
        counts.forEach((name, count) -> joiner.add(count > 1 ? name + " ×" + count : name));
        return joiner.toString();
    }

    private static String displayName(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return "tool";
        }
        if (toolName.startsWith("mcp__")) {
            return toolName.substring("mcp__".length()).replace("__", "/");
        }
        return toolName;
    }
}

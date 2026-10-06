package com.paicli.skill;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * skill 注入缓冲区。
 *
 * 生命周期：LLM 调 load_skill → push 到 buffer → 同一次 run 的下一次调模型之前，
 * 由循环顶部 {@link #drainForInjection} 取出，作为一条 user 消息追加进对话。
 * run 结束前没来得及取的（比如刚加载完就被取消），由 {@link #prependTo} 拼到下一条输入前面。
 *
 * 关键约束：
 * - drain 是一次性消费（防止跨轮重复注入）
 * - 同一会话内最多保留 3 个 skill body（上限 3 个，超出 LRU 淘汰最旧）
 * - 同一 skill 重复 push 会替换旧 body 并刷新到末尾，避免重复
 * - /clear 命令调 clear() 复位
 *
 * 交互式路径只有一个实例：Main 创建后同时交给 ToolRegistry（load_skill 往里写）、
 * ReAct Agent 和 Plan Agent（从里面取）。只读探索子 Agent 不接 buffer，它的工具白名单里也没有 load_skill。
 */
public final class SkillContextBuffer {

    private static final int MAX_SKILLS = 3;

    private final Map<String, String> entries = new LinkedHashMap<>();

    public synchronized void push(String skillName, String body) {
        if (skillName == null || skillName.isBlank() || body == null) {
            return;
        }
        entries.remove(skillName);
        entries.put(skillName, body);
        while (entries.size() > MAX_SKILLS) {
            String oldest = entries.keySet().iterator().next();
            entries.remove(oldest);
        }
    }

    /**
     * 取出全部已积累 skill body 并清空。返回拼接好的 markdown 段，可直接前置到 user message。
     */
    public synchronized String drain() {
        if (entries.isEmpty()) {
            return "";
        }
        List<Map.Entry<String, String>> snapshot = new ArrayList<>(entries.entrySet());
        entries.clear();

        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : snapshot) {
            sb.append("## 已加载 Skill：").append(e.getKey()).append('\n')
                    .append(e.getValue().trim()).append('\n')
                    .append('\n');
        }
        sb.append("---\n");
        return sb.toString();
    }

    /**
     * 把缓冲区里积累的 skill body 前置到 content 之前，并清空缓冲区。
     * buffer 为 null 或空时原样返回 content，所以调用方不必自己判空。
     *
     * <p>{@code contentLabel} 非空时会在 content 前插入一行标签：主 Agent 传「用户输入：」，
     * 把用户原话和前面的 skill 说明书区分开；Plan / SubAgent 的 content 是任务描述而不是
     * 用户原话，传 null 不加标签。</p>
     */
    public static String prependTo(SkillContextBuffer buffer, String content, String contentLabel) {
        if (buffer == null || buffer.isEmpty()) {
            return content;
        }
        String drained = buffer.drain();
        if (drained.isEmpty()) {
            return content;
        }
        String label = contentLabel == null || contentLabel.isBlank() ? "" : contentLabel + "\n";
        return drained + "\n" + label + content;
    }

    /** 不加标签的前置，等价于 {@code prependTo(buffer, content, null)}。 */
    public static String prependTo(SkillContextBuffer buffer, String content) {
        return prependTo(buffer, content, null);
    }

    /**
     * 取出缓冲区里的 skill body，包成一条可以直接追加进对话的消息正文；没有待注入的内容时返回空串。
     *
     * <p>给循环顶部用：模型在一次 run 中途调了 load_skill，正文必须在它下一次调模型之前进对话。
     * 只靠 {@link #prependTo} 的话，正文要等到用户下一条输入才出现——模型照 skill 描述
     * 「先加载再决定用哪条工具链」去做，拿到的却只有一句「已加载」，只能不看说明书接着干。</p>
     *
     * <p>开头那句来源说明不能省：这条消息以 user 身份进历史，不交代的话模型会把它当成用户的新要求。</p>
     */
    public static String drainForInjection(SkillContextBuffer buffer) {
        if (buffer == null || buffer.isEmpty()) {
            return "";
        }
        String drained = buffer.drain();
        if (drained.isEmpty()) {
            return "";
        }
        return "以下是你刚才通过 load_skill 加载的 skill 完整指引，不是用户的新请求；按指引继续当前任务。\n\n"
                + drained;
    }

    public synchronized boolean isEmpty() {
        return entries.isEmpty();
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized void clear() {
        entries.clear();
    }
}

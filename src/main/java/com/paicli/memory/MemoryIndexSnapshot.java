package com.paicli.memory;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 一段对话里给模型看的长期记忆索引：对话开始时生成一次，之后记忆再变，只追加通知、不重写索引。
 *
 * <p>索引在 system prompt 里，排在请求最前面（前面只有工具定义）。以前每轮都按当前记忆重新生成，
 * 记忆一有增删改——模型调 save_memory、/save、浏览器登录态的自动写入、另一个窗口写的——
 * 下一轮的 system prompt 就变了，后面整段历史的提示词缓存全部作废，按原价重算。</p>
 *
 * <p>现在同一段对话里索引一个字不变。对话开始后新增、改过的条目在下一轮开头写成一条通知，
 * 由调用方追加在对话末尾，前缀不动。重新生成只放在缓存本来就要作废的时候：开新会话、/clear、/resume、
 * 压缩之后、换模型，由调用方 {@link #invalidate()}。例外是有条目被删：删掉的多半是错的或可疑的，
 * 不能留在 system prompt 里再补一句「别用它」，所以发现删除就当轮重新生成，接受这一次重算。</p>
 *
 * <p>模型自己用 save_memory 写的不再通知，工具结果里已经有原文（{@link #markKnown}）。
 * 这里只决定这段对话里给模型看什么；存盘不受影响，每次保存照旧当场写进记忆文件。</p>
 */
public final class MemoryIndexSnapshot {

    /** 这段对话 system prompt 里的索引；null 表示下一轮要重新生成。没有可见记忆时是空串，不是 null。 */
    private String index;
    /** 模型在这段对话里已经知道的条目：id → 当时的最后更新时间。 */
    private final Map<String, Instant> known = new HashMap<>();

    MemoryIndexSnapshot() {
    }

    /**
     * 每轮开头调用一次。
     *
     * @param visible 当前项目可见的全部条目；生成索引和比对变化用同一份
     * @param render  条目 → 完整索引
     * @param notify  新增、改过的条目 → 变化通知
     */
    synchronized Refresh refresh(List<MemoryEntry> visible,
                                 Function<List<MemoryEntry>, String> render,
                                 Function<List<MemoryEntry>, String> notify) {
        Set<String> present = new HashSet<>();
        visible.forEach(entry -> present.add(entry.getId()));
        if (index != null && !present.containsAll(known.keySet())) {
            index = null;
        }
        if (index == null) {
            index = render.apply(visible);
            known.clear();
            visible.forEach(entry -> known.put(entry.getId(), entry.getUpdatedAt()));
            return new Refresh(index, "");
        }

        List<MemoryEntry> changed = visible.stream()
                .filter(entry -> {
                    Instant seen = known.get(entry.getId());
                    return seen == null || entry.getUpdatedAt().isAfter(seen);
                })
                .toList();
        changed.forEach(entry -> known.put(entry.getId(), entry.getUpdatedAt()));
        return new Refresh(index, changed.isEmpty() ? "" : notify.apply(changed));
    }

    /** 模型自己写入或更新的条目：工具结果里已经交代过，下一轮不再通知。 */
    synchronized void markKnown(MemoryEntry entry) {
        if (index != null && entry != null) {
            known.put(entry.getId(), entry.getUpdatedAt());
        }
    }

    /** 模型合并更新时删掉的条目：工具结果里说过了，不当成别处删除去重新生成索引。 */
    synchronized void forget(String id) {
        known.remove(id);
    }

    /** 下一轮重新生成。只在提示词缓存本来就要作废的时候调用：/clear、/resume、压缩之后、换模型。 */
    synchronized void invalidate() {
        index = null;
        known.clear();
    }

    /**
     * @param index  这一轮 system prompt 用的索引，同一段对话里不变；没有可见记忆时为空串
     * @param notice 这段对话开始后新增或改过的条目；没有变化时为空串
     */
    public record Refresh(String index, String notice) {
        public boolean hasNotice() {
            return notice != null && !notice.isEmpty();
        }
    }
}

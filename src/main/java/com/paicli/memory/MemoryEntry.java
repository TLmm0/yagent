package com.paicli.memory;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 记忆条目 - Memory 系统的基础数据单元
 *
 * <p>带两个时间：{@code timestamp} 是第一次记下的时间，{@code updatedAt} 是内容最后一次被改的时间，
 * 没改过时两者相同。新说法取代旧说法时（冲突更新）id 和创建时间不变，旧内容进 {@link #getRevisions()}，
 * 用户能看出「从什么改成什么、哪天改的」，改错了也找得回来。</p>
 */
public class MemoryEntry {
    /** 修订历史最多留几版：够看出改动脉络，又不让一条记忆越存越长。 */
    static final int MAX_REVISIONS = 5;

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final String id;
    private final String content;
    private final MemoryType type;
    private final Instant timestamp;
    private final Instant updatedAt;
    private final Map<String, String> metadata;
    private final int tokenCount;
    private final List<Revision> revisions;

    /**
     * 记忆类型。这四类是**写入质量的抓手**——回答「什么值得存」，不是检索用的分类。
     *
     * <p>老的 CONVERSATION / SUMMARY / TOOL_RESULT 服务于已删除的短期记忆「记事本」，
     * 那是存储机制的分类而非语义分类。</p>
     *
     * <p>与 {@code scope}（project / global）部分重叠但不等价：USER 通常是 global、
     * PROJECT 通常是 project，而 FEEDBACK 和 REFERENCE 两种 scope 都合理
     * （「一律用中文回答」是 global feedback，「这个仓库跑测试必须带 -DskipTests=false」
     * 是 project feedback）。</p>
     *
     * <p>另有一处用途：记忆索引超出预算时，USER / FEEDBACK 排在前面先保留（见 {@link MemoryIndexBuilder}），
     * 它们是模型每次都要遵守的偏好。只决定先后，不按类型筛掉任何条目。</p>
     */
    public enum MemoryType {
        /** 用户是谁：角色、专长、长期偏好 */
        USER,
        /** 用户对「你该怎么工作」的指导，必须带上为什么 */
        FEEDBACK,
        /** 进行中的工作、目标、约束，且无法从代码或 git 历史推导 */
        PROJECT,
        /** 外部资源指针：URL、看板、工单 */
        REFERENCE;

        /**
         * 容错解析：未知或已废弃的类型（老数据里的 FACT / CONVERSATION 等）一律归到 PROJECT。
         *
         * <p>这条是数据保护：{@code LongTermMemory.loadFromDisk} 会静默跳过解析失败的条目，
         * 直接用 {@code valueOf} 会让老记忆在枚举改名后无声消失。</p>
         */
        public static MemoryType parseOrDefault(String raw) {
            MemoryType parsed = parseOrNull(raw);
            return parsed == null ? PROJECT : parsed;
        }

        /** 缺省或认不出时返回 null：冲突更新时据此沿用旧条目的类型，而不是改成 PROJECT。 */
        public static MemoryType parseOrNull(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            try {
                return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    /**
     * 被取代的旧内容，以及它当初记下（或上一次改成这样）的时间。
     * 这一版有效到下一版的 {@code recordedAt}，最后一版有效到条目的 {@code updatedAt}。
     */
    public record Revision(String content, Instant recordedAt) {
    }

    public MemoryEntry(String id, String content, MemoryType type, Map<String, String> metadata, int tokenCount) {
        this(id, content, type, Instant.now(), metadata, tokenCount);
    }

    public MemoryEntry(String id, String content, MemoryType type, Instant timestamp,
                       Map<String, String> metadata, int tokenCount) {
        this(id, content, type, timestamp, null, metadata, tokenCount, List.of());
    }

    public MemoryEntry(String id, String content, MemoryType type, Instant timestamp, Instant updatedAt,
                       Map<String, String> metadata, int tokenCount, List<Revision> revisions) {
        this.id = id;
        this.content = content;
        this.type = type;
        this.timestamp = timestamp != null ? timestamp : Instant.now();
        // 缺字段（老数据）或比创建时间还早（手改坏的文件）时按「没改过」处理
        this.updatedAt = updatedAt != null && updatedAt.isAfter(this.timestamp) ? updatedAt : this.timestamp;
        this.metadata = metadata != null ? metadata : Map.of();
        this.tokenCount = tokenCount;
        this.revisions = revisions == null ? List.of() : List.copyOf(revisions);
    }

    public String getId() { return id; }
    public String getContent() { return content; }
    public MemoryType getType() { return type; }
    /** 第一次记下的时间；冲突更新不改它。 */
    public Instant getTimestamp() { return timestamp; }
    /** 内容最后一次被改的时间；没改过时等于 {@link #getTimestamp()}。 */
    public Instant getUpdatedAt() { return updatedAt; }
    public Map<String, String> getMetadata() { return metadata; }
    public int getTokenCount() { return tokenCount; }
    /** 被取代过的旧内容，从旧到新。 */
    public List<Revision> getRevisions() { return revisions; }

    public boolean wasUpdated() {
        return updatedAt.isAfter(timestamp);
    }

    /**
     * 用新内容取代当前内容：id 和创建时间不变，更新时间记为 {@code now}，旧内容进修订历史。
     *
     * @param absorbed 同时并进来的其他条目（它们会被删掉），各自的内容和修订历史一起留档
     */
    MemoryEntry revise(String newContent, MemoryType newType, Map<String, String> newMetadata,
                       Instant now, List<MemoryEntry> absorbed) {
        List<Revision> history = new ArrayList<>(revisions);
        // 只是排版不同（空格、标点、全半角）不算改过，不进修订历史
        if (!MemoryDeduplicator.sameContent(content, newContent)) {
            history.add(new Revision(content, updatedAt));
        }
        for (MemoryEntry other : absorbed) {
            history.addAll(other.revisions);
            if (!MemoryDeduplicator.sameContent(other.content, newContent)) {
                history.add(new Revision(other.content, other.updatedAt));
            }
        }
        history.sort(Comparator.comparing(Revision::recordedAt));
        if (history.size() > MAX_REVISIONS) {
            history = new ArrayList<>(history.subList(history.size() - MAX_REVISIONS, history.size()));
        }
        Instant revisedAt = now.isAfter(timestamp) ? now : timestamp;
        return new MemoryEntry(id, newContent, newType, timestamp, revisedAt, newMetadata,
                estimateTokens(newContent), history);
    }

    /**
     * 粗略估算 token 数（中文约 1.5 字/token，英文约 4 字符/token）
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        long chineseChars = text.chars().filter(c -> c > 0x4E00 && c < 0x9FFF).count();
        long otherChars = text.length() - chineseChars;
        return (int) Math.ceil(chineseChars / 1.5 + otherChars / 4.0);
    }

    /**
     * 给模型看的日期：本地时区的绝对日期。
     *
     * <p>不写「3 天前」：记忆索引在 system prompt 里，相对时间每天都变，会让提示词缓存跟着失效；
     * Runtime Context 里有当前日期，模型自己算得出隔了多久。</p>
     */
    public static String formatDate(Instant instant) {
        return instant == null ? "" : LocalDate.ofInstant(instant, ZoneId.systemDefault()).toString();
    }

    /** 给人看的时间，精确到分钟，用在 {@code /memory list} 这类管理命令里。 */
    public static String formatDateTime(Instant instant) {
        return instant == null ? "" : DATE_TIME.format(LocalDateTime.ofInstant(instant, ZoneId.systemDefault()));
    }

    @Override
    public String toString() {
        return "[%s] %s: %s".formatted(type, id,
                content.length() > 80 ? content.substring(0, 80) + "..." : content);
    }
}

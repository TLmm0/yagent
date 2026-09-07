package com.paicli.memory;

import java.time.Instant;
import java.util.Map;

/**
 * 记忆条目 - Memory 系统的基础数据单元
 */
public class MemoryEntry {
    private final String id;
    private final String content;
    private final MemoryType type;
    private final Instant timestamp;
    private final Map<String, String> metadata;
    private final int tokenCount;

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
            if (raw == null || raw.isBlank()) {
                return PROJECT;
            }
            try {
                return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return PROJECT;
            }
        }
    }

    public MemoryEntry(String id, String content, MemoryType type, Map<String, String> metadata, int tokenCount) {
        this(id, content, type, Instant.now(), metadata, tokenCount);
    }

    public MemoryEntry(String id, String content, MemoryType type, Instant timestamp,
                       Map<String, String> metadata, int tokenCount) {
        this.id = id;
        this.content = content;
        this.type = type;
        this.timestamp = timestamp != null ? timestamp : Instant.now();
        this.metadata = metadata != null ? metadata : Map.of();
        this.tokenCount = tokenCount;
    }

    public String getId() { return id; }
    public String getContent() { return content; }
    public MemoryType getType() { return type; }
    public Instant getTimestamp() { return timestamp; }
    public Map<String, String> getMetadata() { return metadata; }
    public int getTokenCount() { return tokenCount; }

    /**
     * 粗略估算 token 数（中文约 1.5 字/token，英文约 4 字符/token）
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        long chineseChars = text.chars().filter(c -> c > 0x4E00 && c < 0x9FFF).count();
        long otherChars = text.length() - chineseChars;
        return (int) Math.ceil(chineseChars / 1.5 + otherChars / 4.0);
    }

    @Override
    public String toString() {
        return "[%s] %s: %s".formatted(type, id,
                content.length() > 80 ? content.substring(0, 80) + "..." : content);
    }
}

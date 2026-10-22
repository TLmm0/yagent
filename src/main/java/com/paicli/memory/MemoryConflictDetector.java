package com.paicli.memory;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 写入前找出「可能在说同一件事」的已有记忆，交给模型或用户判断是不是冲突。
 *
 * <p>它只负责<b>找出来</b>，不负责<b>判定</b>。「项目用 Java 17」和「项目用 Java 21」字面上只差两个数字，
 * 是新说法取代旧说法，还是两个模块各用各的，只有懂上下文的一方说得清。所以 save_memory 命中候选时不写入，
 * 把候选列给模型，由它用 {@code replaces} 表态；{@link MemoryDeduplicator} 那条「数字或实质文字不同就都保留」
 * 的安全边界不变——算法从不替人决定删哪条。</p>
 *
 * <p>判据是规范化后字符二元组的 Dice 系数。同一句话换了个值（版本号、开关、偏好），二元组大部分重合
 * （Java17 / Java21 构建约 0.8，允许 / 不允许约 0.87）；只是都提到「项目」「使用」的两件事，
 * 只有那几个词重合（多在 0.2 以下）。阈值 0.5 按 {@code MemoryConflictDetectorTest} 里的正反例校准。
 * 用词完全不同的冲突（「蓝绿部署」改成「金丝雀发布」）这里抓不到，靠模型对照索引自己发现——
 * 索引列的是全部可见记忆，不做预筛。</p>
 */
final class MemoryConflictDetector {

    /** 相似度达到这个值才列为候选。 */
    static final double SIMILARITY_THRESHOLD = 0.5;

    /** 最多列几条候选：列多了模型反而不细看。 */
    static final int MAX_CANDIDATES = 3;

    private MemoryConflictDetector() {
    }

    /**
     * 与 {@code incoming} 落在同一存储位置（同一 scope；project 时同一项目）且内容相近的已有条目，
     * 最相近的在前。类型不同也算：同一件事今天归成 user、明天归成 feedback 很常见。
     * 与 incoming 完全重复的不算——那是去重的事，不需要谁来判断。
     */
    static List<MemoryEntry> candidates(MemoryEntry incoming, Collection<MemoryEntry> existing) {
        String incomingText = MemoryDeduplicator.canonicalize(incoming.getContent());
        return existing.stream()
                .filter(entry -> !entry.getId().equals(incoming.getId()))
                .filter(entry -> sameLocation(entry, incoming))
                .filter(entry -> !MemoryDeduplicator.isDuplicate(entry, incoming))
                .map(entry -> new Scored(entry, similarity(incomingText,
                        MemoryDeduplicator.canonicalize(entry.getContent()))))
                .filter(scored -> scored.score() >= SIMILARITY_THRESHOLD)
                .sorted(Comparator.comparingDouble(Scored::score).reversed()
                        .thenComparing(scored -> scored.entry().getUpdatedAt(), Comparator.reverseOrder()))
                .limit(MAX_CANDIDATES)
                .map(Scored::entry)
                .toList();
    }

    /** 两段已规范化文本的字符二元组 Dice 系数，0 到 1。 */
    static double similarity(String canonicalLeft, String canonicalRight) {
        if (canonicalLeft.equals(canonicalRight)) {
            return canonicalLeft.isEmpty() ? 0d : 1d;
        }
        Set<String> left = bigrams(canonicalLeft);
        Set<String> right = bigrams(canonicalRight);
        if (left.isEmpty() || right.isEmpty()) {
            return 0d;
        }
        Set<String> shared = new HashSet<>(left);
        shared.retainAll(right);
        return 2d * shared.size() / (left.size() + right.size());
    }

    private static boolean sameLocation(MemoryEntry left, MemoryEntry right) {
        String scope = LongTermMemory.scopeOf(left);
        if (!scope.equals(LongTermMemory.scopeOf(right))) {
            return false;
        }
        return "global".equals(scope)
                || Objects.equals(left.getMetadata().get("project"), right.getMetadata().get("project"));
    }

    private static Set<String> bigrams(String text) {
        int[] codePoints = text.codePoints().toArray();
        Set<String> grams = new HashSet<>();
        for (int i = 0; i + 1 < codePoints.length; i++) {
            grams.add(new String(codePoints, i, 2));
        }
        return grams;
    }

    private record Scored(MemoryEntry entry, double score) {
    }
}

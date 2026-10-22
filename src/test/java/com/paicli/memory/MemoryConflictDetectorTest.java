package com.paicli.memory;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MemoryConflictDetectorTest {

    private static final Map<String, String> CURRENT = Map.of("scope", "project", "project", "/repo/current");

    /**
     * 同一句话只换了值（版本、开关、符号、语言）——典型的「新说法取代旧说法」，必须列为候选。
     * 这几对正是去重器按安全边界必须保留的那几对：去重不合并，冲突检测把它们交给人判断。
     */
    @Test
    void sameSentenceWithChangedValueIsACandidate() {
        assertCandidate("当前项目必须使用Java17构建", "当前项目必须使用Java21构建");
        assertCandidate("当前项目允许自动提交代码", "当前项目不允许自动提交代码");
        assertCandidate("默认用👍表示同意", "默认用👎表示同意");
        assertCandidate("项目使用 Java 17", "项目改用 Java 21 了");
        assertCandidate("默认用中文回答", "默认用英文回答");
        assertCandidate("Use 2-space indentation in this repo", "Use 4-space indentation in this repo");
    }

    /**
     * 只是都提到「项目」「用户」「默认」的两件事不算候选，否则每存一条都要被拦下来问一次。
     */
    @Test
    void differentFactsSharingCommonWordsAreNotCandidates() {
        assertNotCandidate("项目使用 Java 17", "项目用 GLM-5.3 跑评测");
        assertNotCandidate("当前项目使用 Java 17", "当前项目的数据库是 PostgreSQL 15");
        assertNotCandidate("用户是后端工程师，熟悉 Spring", "用户偏好简洁的回答");
        assertNotCandidate("默认用中文回答", "默认不要替用户 commit");
        assertNotCandidate("提交信息用中文写", "提交前先跑 mvn test");
        assertNotCandidate("The staging server is staging-01.internal", "The staging database is postgres-03");
    }

    /**
     * 只在同一存储位置里找：别的项目、或者 global 和 project 之间不互相列候选——
     * 项目里的设定覆盖 global 偏好是正常用法，不是冲突。
     */
    @Test
    void onlyLooksWithinTheSameScopeAndProject() {
        MemoryEntry incoming = entry("new", "当前项目必须使用Java21构建", MemoryEntry.MemoryType.PROJECT, CURRENT);
        List<MemoryEntry> existing = List.of(
                entry("other-project", "当前项目必须使用Java17构建", MemoryEntry.MemoryType.PROJECT,
                        Map.of("scope", "project", "project", "/repo/other")),
                entry("global", "当前项目必须使用Java17构建", MemoryEntry.MemoryType.PROJECT,
                        Map.of("scope", "global")));

        assertTrue(MemoryConflictDetector.candidates(incoming, existing).isEmpty());
    }

    /**
     * 完全重复归去重管，不需要谁判断；但同样的内容换了个类型存过，算候选——
     * 同一件事今天归成 user、明天归成 feedback 很常见，去重按类型分域管不到。
     */
    @Test
    void sameTypeDuplicatesAreLeftToDedupButCrossTypeCopiesAreCandidates() {
        MemoryEntry incoming = entry("new", "默认用中文回答", MemoryEntry.MemoryType.FEEDBACK, CURRENT);
        List<MemoryEntry> existing = List.of(
                entry("same-type", "默认用中文回答。", MemoryEntry.MemoryType.FEEDBACK, CURRENT),
                entry("other-type", "默认用中文回答", MemoryEntry.MemoryType.USER, CURRENT));

        List<MemoryEntry> candidates = MemoryConflictDetector.candidates(incoming, existing);

        assertEquals(List.of("other-type"), candidates.stream().map(MemoryEntry::getId).toList());
    }

    /**
     * 最像的排在前面，最多列 {@link MemoryConflictDetector#MAX_CANDIDATES} 条。
     */
    @Test
    void mostSimilarFirstAndCapped() {
        MemoryEntry incoming = entry("new", "当前项目必须使用Java21构建", MemoryEntry.MemoryType.PROJECT, CURRENT);
        List<MemoryEntry> existing = List.of(
                entry("loose", "当前项目必须使用Maven构建", MemoryEntry.MemoryType.PROJECT, CURRENT),
                entry("close", "当前项目必须使用Java17构建", MemoryEntry.MemoryType.PROJECT, CURRENT),
                entry("close-2", "当前项目必须使用Java11构建", MemoryEntry.MemoryType.PROJECT, CURRENT),
                entry("close-3", "当前项目必须使用Java8构建", MemoryEntry.MemoryType.PROJECT, CURRENT),
                entry("close-4", "当前项目必须使用Java25构建", MemoryEntry.MemoryType.PROJECT, CURRENT));

        List<MemoryEntry> candidates = MemoryConflictDetector.candidates(incoming, existing);

        assertEquals(MemoryConflictDetector.MAX_CANDIDATES, candidates.size());
        assertFalse(candidates.stream().anyMatch(candidate -> candidate.getId().equals("loose")), candidates.toString());
    }

    private static void assertCandidate(String existing, String incoming) {
        List<MemoryEntry> candidates = MemoryConflictDetector.candidates(
                entry("new", incoming, MemoryEntry.MemoryType.PROJECT, CURRENT),
                List.of(entry("old", existing, MemoryEntry.MemoryType.PROJECT, CURRENT)));
        assertEquals(1, candidates.size(), () -> "应列为候选: " + existing + " | " + incoming + " 相似度 "
                + similarity(existing, incoming));
    }

    private static void assertNotCandidate(String existing, String incoming) {
        List<MemoryEntry> candidates = MemoryConflictDetector.candidates(
                entry("new", incoming, MemoryEntry.MemoryType.PROJECT, CURRENT),
                List.of(entry("old", existing, MemoryEntry.MemoryType.PROJECT, CURRENT)));
        assertTrue(candidates.isEmpty(), () -> "不该列为候选: " + existing + " | " + incoming + " 相似度 "
                + similarity(existing, incoming));
    }

    private static double similarity(String left, String right) {
        return MemoryConflictDetector.similarity(
                MemoryDeduplicator.canonicalize(left), MemoryDeduplicator.canonicalize(right));
    }

    private static MemoryEntry entry(String id, String content, MemoryEntry.MemoryType type,
                                     Map<String, String> metadata) {
        return new MemoryEntry(id, content, type, metadata, MemoryEntry.estimateTokens(content));
    }
}

package com.paicli.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LongTermMemoryTest {
    @TempDir
    Path tempDir;

    private LongTermMemory memory;

    @BeforeEach
    void setUp() {
        memory = new LongTermMemory(tempDir.toFile());
    }

    /**
     * 最基本的存取：按 id 写入后能取回。
     */
    @Test
    void shouldStoreAndRetrieve() {
        MemoryEntry entry = new MemoryEntry("fact-1", "项目使用Java 17", MemoryEntry.MemoryType.PROJECT, null, 10);
        memory.store(entry);

        assertTrue(memory.retrieve("fact-1").isPresent());
        assertEquals("项目使用Java 17", memory.retrieve("fact-1").get().getContent());
    }

    /**
     * 内容完全相同的记忆只保留一条。
     */
    @Test
    void shouldDeduplicateSameContent() {
        MemoryEntry entry1 = new MemoryEntry("fact-1", "相同内容", MemoryEntry.MemoryType.PROJECT, null, 5);
        MemoryEntry entry2 = new MemoryEntry("fact-2", "相同内容", MemoryEntry.MemoryType.PROJECT, null, 5);

        memory.store(entry1);
        memory.store(entry2);

        assertEquals(1, memory.size());
    }

    /**
     * 同一去重域内，仅排版差异（空格、标点、大小写）的变体视为重复。
     * 避免同一条规则因为写法不同被存成好几条。
     */
    @Test
    void shouldDeduplicateNormalizedFormattingVariantsInSameDomain() {
        Map<String, String> domain = Map.of(
                "scope", "project",
                "project", "/repo/current"
        );
        memory.store(new MemoryEntry(
                "fact-1",
                "  当前项目使用 Ｊａｖａ １７。\n",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                10
        ));
        memory.store(new MemoryEntry(
                "fact-2",
                "当前项目使用java17.",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                10
        ));

        assertEquals(1, memory.size());
        assertTrue(memory.retrieve("fact-1").isPresent());
    }

    /**
     * 同一去重域内保守的语法变体也算重复。
     * 保守的意思是：只归并明显同义的改写，不做激进的语义合并。
     */
    @Test
    void shouldDeduplicateConservativeGrammaticalVariantInSameDomain() {
        Map<String, String> domain = Map.of(
                "scope", "project",
                "project", "/repo/current"
        );
        memory.store(new MemoryEntry(
                "fact-1",
                "当前项目使用Java17开发",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                10
        ));
        memory.store(new MemoryEntry(
                "fact-2",
                "当前项目使用的是Java17开发",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                10
        ));

        assertEquals(1, memory.size());
    }

    /**
     * 不同 MemoryType 之间不去重。
     * 去重域由 type + scope + project 共同限定。
     */
    @Test
    void shouldNotDeduplicateAcrossMemoryTypes() {
        memory.store(new MemoryEntry(
                "fact-1",
                "默认用中文回答",
                MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global"),
                5
        ));
        memory.store(new MemoryEntry(
                "summary-1",
                "默认用中文回答",
                MemoryEntry.MemoryType.REFERENCE,
                Map.of("scope", "global"),
                5
        ));

        assertEquals(2, memory.size());
    }

    /**
     * global 与 project 作用域之间不去重 —— 可见性不同，不能互相顶掉。
     */
    @Test
    void shouldNotDeduplicateAcrossGlobalAndProjectScopes() {
        memory.store(new MemoryEntry(
                "global",
                "默认用中文回答",
                MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global"),
                5
        ));
        memory.store(new MemoryEntry(
                "project",
                "默认用中文回答",
                MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/current"),
                5
        ));

        assertEquals(2, memory.size());
    }

    /**
     * 不同项目之间不去重，即便内容一样。
     */
    @Test
    void shouldNotDeduplicateAcrossProjects() {
        memory.store(new MemoryEntry(
                "project-a",
                "项目使用Java17",
                MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/a"),
                5
        ));
        memory.store(new MemoryEntry(
                "project-b",
                "项目使用Java17",
                MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/b"),
                5
        ));

        assertEquals(2, memory.size());
    }

    /**
     * project 作用域但缺 project key 的记忆不参与去重。
     * 缺 key 意味着归属不明，宁可多存也不要误杀。
     */
    @Test
    void projectScopeWithoutProjectKeyShouldNotBeDeduplicated() {
        Map<String, String> incompleteDomain = Map.of("scope", "project");
        memory.store(new MemoryEntry(
                "fact-1",
                "项目使用Java17",
                MemoryEntry.MemoryType.PROJECT,
                incompleteDomain,
                5
        ));
        memory.store(new MemoryEntry(
                "fact-2",
                "项目使用Java17",
                MemoryEntry.MemoryType.PROJECT,
                incompleteDomain,
                5
        ));

        assertEquals(2, memory.size());
    }

    /**
     * 语义相反或关键信息不同的记忆必须全部保留，一条都不能被去重误杀。
     * 场景：Java17 vs Java21、C vs C++、中文 vs 繁体中文、允许 vs 不允许自动提交、👍 vs 👎。
     * 这是去重规则的安全边界 —— 归一化太狠会把互相矛盾的事实合并成一条，后果比重复严重得多。
     */
    @Test
    void shouldKeepConflictingNumbersCodeMarkersAndMeaningfulWords() {
        Map<String, String> domain = Map.of(
                "scope", "project",
                "project", "/repo/current"
        );
        memory.store(new MemoryEntry(
                "java-17",
                "当前项目必须使用Java17构建",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                8
        ));
        memory.store(new MemoryEntry(
                "java-21",
                "当前项目必须使用Java21构建",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                8
        ));
        memory.store(new MemoryEntry(
                "c",
                "代码示例使用C",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                5
        ));
        memory.store(new MemoryEntry(
                "cpp",
                "代码示例使用C++",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                5
        ));
        memory.store(new MemoryEntry(
                "simple",
                "默认使用中文回答所有技术问题",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                8
        ));
        memory.store(new MemoryEntry(
                "traditional",
                "默认使用繁体中文回答所有技术问题",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                8
        ));
        memory.store(new MemoryEntry(
                "allow-auto-commit",
                "当前项目允许自动提交代码",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                8
        ));
        memory.store(new MemoryEntry(
                "deny-auto-commit",
                "当前项目不允许自动提交代码",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                8
        ));
        memory.store(new MemoryEntry(
                "thumbs-up",
                "默认用👍表示同意",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                5
        ));
        memory.store(new MemoryEntry(
                "thumbs-down",
                "默认用👎表示同意",
                MemoryEntry.MemoryType.PROJECT,
                domain,
                5
        ));

        assertEquals(10, memory.size());
    }

    /**
     * 多线程同时写入同一条内容时，去重判断与写入必须是原子的。
     * 并发下不能出现两个线程都判定不重复、结果存进两条。
     */
    @Test
    void concurrentDuplicateStoresShouldBeAtomic() throws Exception {
        int workers = 12;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workers);
        Map<String, String> domain = Map.of(
                "scope", "project",
                "project", "/repo/current"
        );
        try {
            for (int i = 0; i < workers; i++) {
                int index = i;
                executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        memory.store(new MemoryEntry(
                                "fact-" + index,
                                "并发保存时也只能留下同一条事实",
                                MemoryEntry.MemoryType.PROJECT,
                                domain,
                                7
                        ));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, memory.size());
        assertEquals(7, memory.getTokenCount());
        assertEquals(1, new LongTermMemory(tempDir.toFile()).size());
    }

    /**
     * 用同一 id 覆盖写入时，token 计数要减去旧值再加新值。
     * 否则计数只增不减，长期记忆的预算统计会越飘越离谱。
     */
    @Test
    void replacingSameIdShouldKeepTokenCountAccurate() {
        memory.store(new MemoryEntry(
                "fact-1",
                "项目使用Java17",
                MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/current"),
                5
        ));
        memory.store(new MemoryEntry(
                "fact-1",
                "项目使用Python开发",
                MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/current"),
                9
        ));

        assertEquals(1, memory.size());
        assertEquals(9, memory.getTokenCount());
        assertEquals("项目使用Python开发", memory.retrieve("fact-1").orElseThrow().getContent());
    }

    /**
     * 按单个关键词检索。
     */
    @Test
    void shouldSearchByKeywords() {
        memory.store(new MemoryEntry("f1", "用户偏好使用IntelliJ IDEA", MemoryEntry.MemoryType.PROJECT, null, 10));
        memory.store(new MemoryEntry("f2", "项目路径: /home/user/project", MemoryEntry.MemoryType.PROJECT, null, 10));

        var results = memory.search("IntelliJ", 5);
        assertEquals(1, results.size());
    }

    /**
     * 按多个关键词检索。
     */
    @Test
    void shouldSearchByMultipleKeywords() {
        memory.store(new MemoryEntry("f1", "用户偏好使用Java开发", MemoryEntry.MemoryType.PROJECT, null, 10));

        var results = memory.search("Java 偏好", 5);
        assertFalse(results.isEmpty());
    }

    /**
     * 中文检索不能依赖空格分词。
     * 中文不以空格分隔，按空格切词会导致完全搜不到。
     */
    @Test
    void shouldSearchChineseWithoutRelyingOnSpaces() {
        memory.store(new MemoryEntry("f1", "用户偏好使用Java开发", MemoryEntry.MemoryType.PROJECT, null, 10));

        var results = memory.search("偏好设置", 5);
        assertFalse(results.isEmpty());
    }

    /**
     * 按 id 删除记忆。
     */
    @Test
    void shouldDeleteEntry() {
        memory.store(new MemoryEntry("f1", "测试内容", MemoryEntry.MemoryType.PROJECT, null, 5));
        assertTrue(memory.delete("f1"));
        assertEquals(0, memory.size());
    }

    /**
     * 按 MemoryType 筛选。
     */
    @Test
    void shouldFilterByType() {
        memory.store(new MemoryEntry("f1", "事实1", MemoryEntry.MemoryType.PROJECT, null, 5));
        memory.store(new MemoryEntry("s1", "摘要1", MemoryEntry.MemoryType.REFERENCE, null, 5));

        var facts = memory.getByType(MemoryEntry.MemoryType.PROJECT);
        assertEquals(1, facts.size());
    }

    /**
     * 写入落盘后能重新加载回来（跨进程存活）。
     */
    @Test
    void shouldPersistAndReload() {
        memory.store(new MemoryEntry("f1", "持久化测试内容", MemoryEntry.MemoryType.PROJECT, null, 10));
        memory.store(new MemoryEntry("s1", "摘要测试", MemoryEntry.MemoryType.REFERENCE, null, 8));

        // 创建新实例，从磁盘加载
        LongTermMemory reloaded = new LongTermMemory(tempDir.toFile());
        assertEquals(2, reloaded.size());
        assertTrue(reloaded.retrieve("f1").isPresent());
    }

    /**
     * 重新加载后时间戳保持原值，不能被重置成加载时间。
     * 时间戳参与检索的时间衰减计算，重置会让老记忆凭空变新。
     */
    @Test
    void shouldPreserveTimestampAfterReload() {
        Instant timestamp = Instant.parse("2026-04-20T12:34:56Z");
        memory.store(new MemoryEntry("f1", "带时间戳的事实", MemoryEntry.MemoryType.PROJECT, timestamp, null, 10));

        LongTermMemory reloaded = new LongTermMemory(tempDir.toFile());
        assertEquals(timestamp, reloaded.retrieve("f1").orElseThrow().getTimestamp());
    }

    /**
     * 按项目 key 过滤：只返回当前项目可见的记忆。
     */
    @Test
    void shouldFilterProjectScopedMemories() {
        memory.store(new MemoryEntry("global", "默认用中文回答", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global"), 10));
        memory.store(new MemoryEntry("project-a", "项目A使用 Java 17", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/a"), 10));
        memory.store(new MemoryEntry("project-b", "项目B使用 Python", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/b"), 10));

        var visible = memory.getAll("/repo/a");

        assertEquals(2, visible.size());
        assertTrue(visible.stream().anyMatch(entry -> entry.getId().equals("global")));
        assertTrue(visible.stream().anyMatch(entry -> entry.getId().equals("project-a")));
        assertTrue(visible.stream().noneMatch(entry -> entry.getId().equals("project-b")));
    }

    /**
     * 历史遗留的无 scope 记忆按 global 处理。
     * 向后兼容：老数据不能因为缺字段就突然不可见。
     */
    @Test
    void legacyMemoriesWithoutScopeRemainGlobal() {
        MemoryEntry legacy = new MemoryEntry("legacy", "历史偏好", MemoryEntry.MemoryType.PROJECT, null, 10);

        assertEquals("global", LongTermMemory.scopeOf(legacy));
        assertTrue(LongTermMemory.isVisibleInProject(legacy, "/repo/current"));
    }

    /**
     * 老 JSON 里的旧类型（FACT / CONVERSATION / SUMMARY / TOOL_RESULT）必须还能加载。
     *
     * <p>这是本次枚举改名唯一可能造成数据丢失的地方：{@code mapToEntry} 解析失败返回 null，
     * 而 {@code loadFromDisk} 会静默跳过 null——用 {@code valueOf} 的话老记忆会无声消失，
     * 用户看到的现象是「我存过的东西不见了」且没有任何报错。</p>
     */
    @Test
    void legacyMemoryTypesLoadAsProjectInsteadOfBeingDropped() throws Exception {
        java.nio.file.Path storage = tempDir.resolve("long_term_memory.json");
        java.nio.file.Files.writeString(storage, """
                [
                  {"id":"old-1","content":"老的事实记忆","type":"FACT",
                   "timestamp":"2026-01-01T00:00:00Z","metadata":{"scope":"global"},"tokenCount":10},
                  {"id":"old-2","content":"老的对话记忆","type":"CONVERSATION",
                   "timestamp":"2026-01-01T00:00:00Z","metadata":{"scope":"global"},"tokenCount":10}
                ]
                """);

        LongTermMemory reloaded = new LongTermMemory(tempDir.toFile());

        assertEquals(2, reloaded.size(), "旧类型的记忆不能被静默丢弃");
        assertEquals(MemoryEntry.MemoryType.PROJECT,
                reloaded.retrieve("old-1").orElseThrow().getType());
        assertEquals(MemoryEntry.MemoryType.PROJECT,
                reloaded.retrieve("old-2").orElseThrow().getType());
    }

    /**
     * 类型字段缺失或是空串时同样归到 PROJECT，不抛异常。
     */
    @Test
    void missingMemoryTypeFallsBackToProject() {
        assertEquals(MemoryEntry.MemoryType.PROJECT, MemoryEntry.MemoryType.parseOrDefault(null));
        assertEquals(MemoryEntry.MemoryType.PROJECT, MemoryEntry.MemoryType.parseOrDefault("  "));
        assertEquals(MemoryEntry.MemoryType.PROJECT, MemoryEntry.MemoryType.parseOrDefault("NOPE"));
        assertEquals(MemoryEntry.MemoryType.USER, MemoryEntry.MemoryType.parseOrDefault("user"));
        assertEquals(MemoryEntry.MemoryType.FEEDBACK, MemoryEntry.MemoryType.parseOrDefault("FEEDBACK"));
    }
}

package com.paicli.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MemoryIndexBuilderTest {
    @TempDir
    Path tempDir;

    private LongTermMemory longTerm;
    private MemoryIndexBuilder builder;

    @BeforeEach
    void setUp() {
        longTerm = new LongTermMemory(tempDir.toFile());
        builder = new MemoryIndexBuilder(longTerm);
    }

    /**
     * 没有记忆时不注入任何东西，别在 system prompt 里留个空标题。
     */
    @Test
    void shouldReturnEmptyWhenNoMemories() {
        assertEquals("", builder.buildMemoryIndex(1000, "/repo/current"));
    }

    /**
     * 短条目整条进索引，模型不需要再调 recall_memory。
     * 这是常态——save_memory 本来就要求写入的事实精炼。
     */
    @Test
    void shouldInlineShortEntriesWithoutExpandMarker() {
        longTerm.store(new MemoryEntry("fact-short", "本机 mvn 不在 PATH，用 IntelliJ 内置 Maven",
                MemoryEntry.MemoryType.PROJECT, Map.of("scope", "global"), 10));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        assertTrue(index.contains("fact-short"), index);
        assertTrue(index.contains("本机 mvn 不在 PATH，用 IntelliJ 内置 Maven"), index);
        String line = index.lines().filter(l -> l.startsWith("- `fact-short`")).findFirst().orElseThrow();
        assertFalse(line.contains(MemoryIndexBuilder.EXPAND_MARKER), line);
    }

    /**
     * 每行带最后更新日期：模型靠它分新旧——两条说法矛盾时以新的为准，太久没动的版本、配置类记忆先核实。
     * 写绝对日期，不写「3 天前」，否则 system prompt 每天都变、提示词缓存跟着失效。
     */
    @Test
    void indexLinesCarryTheLastUpdatedDate() {
        Instant created = Instant.parse("2026-04-20T12:00:00Z");
        longTerm.store(new MemoryEntry("fact-dated", "生产环境用蓝绿部署", MemoryEntry.MemoryType.PROJECT,
                created, Map.of("scope", "global"), 10));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        assertTrue(index.contains("- `fact-dated` [global · " + MemoryEntry.formatDate(created) + "] 生产环境用蓝绿部署"),
                index);
        assertTrue(index.contains("以日期新的为准"), "索引开头要说清日期怎么用: " + index);
    }

    /**
     * 同一作用域内按最后更新时间排：刚改过的老条目排到前面，预算不够时先截掉最久没动的。
     */
    @Test
    void recentlyUpdatedEntriesComeFirstWithinScope() {
        Map<String, String> global = Map.of("scope", "global");
        longTerm.store(new MemoryEntry("old-but-updated", "当前项目必须使用Java17构建", MemoryEntry.MemoryType.PROJECT,
                Instant.parse("2026-01-01T00:00:00Z"), global, 10));
        longTerm.store(new MemoryEntry("newer", "生产环境用蓝绿部署", MemoryEntry.MemoryType.PROJECT,
                Instant.parse("2026-03-01T00:00:00Z"), global, 10));
        longTerm.replace(List.of("old-but-updated"), "/repo/current",
                old -> new LongTermMemory.Draft("当前项目必须使用Java21构建", old.getType(), old.getMetadata()));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        assertTrue(index.indexOf("old-but-updated") < index.indexOf("newer"), index);
    }

    /**
     * 超长条目只给摘要并标记，全文留给 recall_memory。
     */
    @Test
    void shouldTruncateLongEntriesAndMarkThemExpandable() {
        String longContent = "这是一条很长的记忆。".repeat(40);
        longTerm.store(new MemoryEntry("fact-long", longContent,
                MemoryEntry.MemoryType.PROJECT, Map.of("scope", "global"),
                MemoryEntry.estimateTokens(longContent)));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        assertTrue(index.contains(MemoryIndexBuilder.EXPAND_MARKER), index);
        assertFalse(index.contains(longContent), "全文不该进索引，应该留给 recall_memory");
        assertTrue(index.contains("fact-long"), index);
    }

    /**
     * 写入时给了 summary 就用它，比截断内容更准。
     */
    @Test
    void shouldPreferStoredSummaryOverTruncation() {
        String longContent = "细节很多的一段内容。".repeat(40);
        longTerm.store(new MemoryEntry("fact-sum", longContent, MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global", "summary", "部署流程的完整约定"),
                MemoryEntry.estimateTokens(longContent)));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        assertTrue(index.contains("部署流程的完整约定"), index);
    }

    /**
     * 索引是一行一条，内容里的换行不能破坏结构。
     */
    @Test
    void shouldFlattenNewlinesInsideIndexLines() {
        longTerm.store(new MemoryEntry("fact-nl", "第一行\n第二行", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global"), 10));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        assertTrue(index.contains("第一行 第二行"), index);
    }

    /**
     * 只注入 global 和当前项目的记忆。
     * 其它项目的记忆不能串到当前会话里 —— 从 MemoryRetrieverTest 迁移，语义不变。
     */
    @Test
    void shouldIndexOnlyGlobalAndCurrentProjectLongTermMemory() {
        longTerm.store(new MemoryEntry("global", "默认用中文回答", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global"), 10));
        longTerm.store(new MemoryEntry("current", "当前项目使用 Java 17", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/current"), 10));
        longTerm.store(new MemoryEntry("other", "其他项目使用 Python", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/other"), 10));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        assertTrue(index.contains("当前项目使用 Java 17"), index);
        assertTrue(index.contains("默认用中文回答"), index);
        assertFalse(index.contains("其他项目使用 Python"), index);
    }

    /**
     * 关键回归：查询词与记忆用词零重叠时也必须出现在索引里。
     * 老实现在这里必然失败 —— computeRelevanceScore 的 matchedWords == 0 直接返回 0，
     * 「上次那个发布的事」永远召回不到「生产环境用蓝绿部署」。
     */
    @Test
    void shouldIndexEntriesRegardlessOfQueryWordOverlap() {
        longTerm.store(new MemoryEntry("fact-deploy", "生产环境用蓝绿部署",
                MemoryEntry.MemoryType.PROJECT, Map.of("scope", "global"), 10));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        assertTrue(index.contains("生产环境用蓝绿部署"),
                "索引不做关键词预筛，所有可见记忆都应列出，由模型判断相关性");
    }

    /**
     * 预算不够时截断，但要告知还有多少条、怎么够到 —— 不能静默丢弃。
     */
    @Test
    void shouldTruncateOnBudgetAndTellHowToReachTheRest() {
        for (int i = 0; i < 40; i++) {
            longTerm.store(new MemoryEntry("fact-" + i, "第 " + i + " 条长期记忆内容占位文本",
                    MemoryEntry.MemoryType.PROJECT, Map.of("scope", "global"), 10));
        }

        String index = builder.buildMemoryIndex(60, "/repo/current");

        assertTrue(index.contains("未列出"), index);
        assertTrue(index.contains("recall_memory"), index);
    }

    /**
     * 预算极小时至少留一条，否则索引退化成一个只有提示没有内容的空壳。
     */
    @Test
    void shouldAlwaysRenderAtLeastOneEntryEvenWhenBudgetIsTiny() {
        longTerm.store(new MemoryEntry("fact-a", "内容 A", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global"), 10));
        longTerm.store(new MemoryEntry("fact-b", "内容 B", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global"), 10));

        String index = builder.buildMemoryIndex(1, "/repo/current");

        assertTrue(index.contains("fact-a") || index.contains("fact-b"), index);
        assertTrue(index.contains("未列出"), index);
    }

    /**
     * project scope 优先保留 —— 预算紧张时当前项目的记忆比 global 更相关。
     */
    @Test
    void shouldPreferProjectScopedEntriesWhenBudgetIsTight() {
        for (int i = 0; i < 20; i++) {
            longTerm.store(new MemoryEntry("g-" + i, "全局记忆 " + i, MemoryEntry.MemoryType.PROJECT,
                    Map.of("scope", "global"), 10));
        }
        longTerm.store(new MemoryEntry("p-1", "当前项目的关键约定", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/current"), 10));

        String index = builder.buildMemoryIndex(40, "/repo/current");

        assertTrue(index.contains("当前项目的关键约定"), index);
    }

    /**
     * 预算紧张时偏好先保留：只按修改时间排的话，一条早早定下、一直没改过的偏好会最先被截掉，
     * 而它恰恰要模型每次都主动遵守。被挤掉的项目事实还能用 recall_memory 搜到。
     */
    @Test
    void oldPreferencesSurviveTruncationAheadOfNewerFacts() {
        longTerm.store(new MemoryEntry("pref-old", "回答一律用中文", MemoryEntry.MemoryType.FEEDBACK,
                Instant.parse("2025-01-01T00:00:00Z"), Map.of("scope", "global"), 10));
        for (int i = 0; i < 20; i++) {
            longTerm.store(new MemoryEntry("fact-" + i, "第 " + i + " 条项目事实占位文本", MemoryEntry.MemoryType.PROJECT,
                    Instant.parse("2026-10-01T00:00:00Z").plusSeconds(i),
                    Map.of("scope", "project", "project", "/repo/current"), 10));
        }

        String index = builder.buildMemoryIndex(60, "/repo/current");

        assertTrue(index.contains("回答一律用中文"), index);
        assertTrue(index.contains("未列出"), "预算应当截掉一部分事实: " + index);
    }

    /**
     * 排列顺序：偏好（user / feedback）在事实（project / reference）前面；同一类里当前项目的在前；
     * 再按最后修改时间，新的在前。
     */
    @Test
    void preferencesComeFirstThenCurrentProjectThenRecency() {
        Map<String, String> current = Map.of("scope", "project", "project", "/repo/current");
        Map<String, String> global = Map.of("scope", "global");
        longTerm.store(new MemoryEntry("fact-current", "发布走蓝绿部署", MemoryEntry.MemoryType.PROJECT,
                Instant.parse("2026-10-01T00:00:00Z"), current, 10));
        longTerm.store(new MemoryEntry("link-global", "需求看板在内网 wiki 首页", MemoryEntry.MemoryType.REFERENCE,
                Instant.parse("2026-10-02T00:00:00Z"), global, 10));
        longTerm.store(new MemoryEntry("pref-global", "用户是 Java 后端开发", MemoryEntry.MemoryType.USER,
                Instant.parse("2025-01-01T00:00:00Z"), global, 10));
        longTerm.store(new MemoryEntry("pref-current", "这个仓库跑测试必须带 -DskipTests=false",
                MemoryEntry.MemoryType.FEEDBACK, Instant.parse("2025-06-01T00:00:00Z"), current, 10));
        longTerm.store(new MemoryEntry("pref-global-newer", "回答一律用中文", MemoryEntry.MemoryType.FEEDBACK,
                Instant.parse("2025-03-01T00:00:00Z"), global, 10));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        List<String> order = List.of("pref-current", "pref-global-newer", "pref-global", "fact-current", "link-global");
        for (int i = 1; i < order.size(); i++) {
            int previous = index.indexOf("`" + order.get(i - 1) + "`");
            int next = index.indexOf("`" + order.get(i) + "`");
            assertTrue(previous >= 0 && previous < next,
                    order.get(i - 1) + " 应排在 " + order.get(i) + " 前面: " + index);
        }
    }

    /**
     * 索引里的 id 必须能原样喂给 recall_memory —— 防止两边格式漂移。
     */
    @Test
    void indexedIdsShouldBeRecallable() {
        longTerm.store(new MemoryEntry("fact-xyz", "可召回的内容", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "global"), 10));

        String index = builder.buildMemoryIndex(1000, "/repo/current");

        int start = index.indexOf('`') + 1;
        String id = index.substring(start, index.indexOf('`', start));
        assertTrue(longTerm.retrieve(id).isPresent(), "索引里的 id 取不回记忆: " + id);
    }
}

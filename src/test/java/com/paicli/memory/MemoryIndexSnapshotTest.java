package com.paicli.memory;

import com.paicli.context.ContextProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 长期记忆索引一段对话只生成一次：记忆中途的变化走通知，system prompt 里的索引一个字不变，
 * 否则后面整段历史的提示词缓存都要作废。
 */
class MemoryIndexSnapshotTest {
    private static final int BUDGET = 1000;
    private static final Instant LONG_AGO = Instant.parse("2026-01-01T00:00:00Z");

    @TempDir
    Path tempDir;

    private LongTermMemory longTerm;
    private MemoryManager manager;

    @BeforeEach
    void setUp() {
        longTerm = new LongTermMemory(tempDir.toFile());
        manager = new MemoryManager(null, 32768, 128000, longTerm);
    }

    /**
     * /save、浏览器登录态的自动写入这类模型看不见的写入：索引不变，新条目在下一轮写成通知，只通知一次。
     */
    @Test
    void newEntriesComeAsNoticeWhileIndexStaysIdentical() {
        storeGlobal("fact-a", "跑测试要带 -DskipTests=false");
        MemoryIndexSnapshot.Refresh first = manager.refreshMemoryIndex(BUDGET);
        assertTrue(first.index().contains("跑测试要带 -DskipTests=false"), first.index());
        assertFalse(first.hasNotice());

        manager.storeFact("回答一律用中文", "global");
        MemoryIndexSnapshot.Refresh second = manager.refreshMemoryIndex(BUDGET);

        assertEquals(first.index(), second.index(), "记忆变了也不能改写这段对话的索引");
        assertTrue(second.notice().contains("长期记忆有更新"), second.notice());
        assertTrue(second.notice().contains("回答一律用中文"), second.notice());
        assertFalse(second.notice().contains("跑测试要带"), "通知只列变化的条目: " + second.notice());

        MemoryIndexSnapshot.Refresh third = manager.refreshMemoryIndex(BUDGET);
        assertEquals(first.index(), third.index());
        assertFalse(third.hasNotice(), "已经通知过的不再重复: " + third.notice());
    }

    /** 没有记忆时索引是空串；之后存进来的第一条同样走通知，不重写索引。 */
    @Test
    void firstEntryAfterAnEmptyStartIsAnnouncedToo() {
        MemoryIndexSnapshot.Refresh first = manager.refreshMemoryIndex(BUDGET);
        assertEquals("", first.index());

        manager.storeFact("回答一律用中文", "global");
        MemoryIndexSnapshot.Refresh second = manager.refreshMemoryIndex(BUDGET);

        assertEquals("", second.index());
        assertTrue(second.notice().contains("回答一律用中文"), second.notice());
    }

    /** 改过的条目写成新内容通知，索引里的旧说法不动，靠通知里的「同一 id 以这里为准」覆盖。 */
    @Test
    void updatedEntryIsAnnouncedWithNewContent() {
        storeGlobal("fact-java", "当前项目使用 Java 17 构建");
        MemoryIndexSnapshot.Refresh first = manager.refreshMemoryIndex(BUDGET);

        manager.replaceFact(List.of("fact-java"), "当前项目使用 Java 21 构建", null, null, null);
        MemoryIndexSnapshot.Refresh second = manager.refreshMemoryIndex(BUDGET);

        assertEquals(first.index(), second.index());
        assertTrue(second.notice().contains("`fact-java`"), second.notice());
        assertTrue(second.notice().contains("Java 21"), second.notice());
    }

    /**
     * 模型自己用 save_memory 写的、改的、合并的，工具结果里已经交代过：不再通知，
     * 合并时删掉的条目也不当成别处删除去重新生成索引。
     */
    @Test
    void ownSaveMemoryWritesNeitherNotifyNorRegenerate() {
        storeGlobal("fact-a", "发布走蓝绿部署");
        storeGlobal("fact-b", "发布前先跑冒烟测试");
        MemoryIndexSnapshot.Refresh first = manager.refreshMemoryIndex(BUDGET);

        manager.saveFromTool("用户是 Java 后端开发", "global", null, "user", "none");
        manager.saveFromTool("发布走蓝绿部署，发布前先跑冒烟测试", null, null, null, "fact-a,fact-b");
        MemoryIndexSnapshot.Refresh second = manager.refreshMemoryIndex(BUDGET);

        assertFalse(longTerm.retrieve("fact-b").isPresent(), "前提：fact-b 已经被合并删掉");
        assertEquals(first.index(), second.index(), "模型自己合并删掉的条目不该触发重新生成");
        assertFalse(second.hasNotice(), second.notice());
    }

    /** 有条目被删就当轮重新生成：删掉的多半是错的或可疑的，不能还留在 system prompt 里。 */
    @Test
    void deletionRegeneratesIndexRightAway() {
        storeGlobal("fact-a", "发布走蓝绿部署");
        storeGlobal("fact-wrong", "这条记错了");
        MemoryIndexSnapshot.Refresh first = manager.refreshMemoryIndex(BUDGET);
        assertTrue(first.index().contains("这条记错了"), first.index());

        manager.deleteLongTerm("fact-wrong");
        MemoryIndexSnapshot.Refresh second = manager.refreshMemoryIndex(BUDGET);

        assertFalse(second.index().contains("这条记错了"), second.index());
        assertTrue(second.index().contains("发布走蓝绿部署"), second.index());
        assertFalse(second.hasNotice());
    }

    /** 另一个窗口写进记忆文件的条目，这个会话下一轮也会收到通知。 */
    @Test
    void entriesWrittenByAnotherProcessAreAnnounced() {
        storeGlobal("fact-a", "发布走蓝绿部署");
        MemoryIndexSnapshot.Refresh first = manager.refreshMemoryIndex(BUDGET);

        LongTermMemory otherSession = new LongTermMemory(tempDir.toFile());
        otherSession.store(new MemoryEntry("fact-other", "另一个窗口存的偏好", MemoryEntry.MemoryType.FEEDBACK,
                Map.of("scope", "global"), 10));
        MemoryIndexSnapshot.Refresh second = manager.refreshMemoryIndex(BUDGET);

        assertEquals(first.index(), second.index());
        assertTrue(second.notice().contains("另一个窗口存的偏好"), second.notice());
    }

    /** /clear、/resume、压缩之后、换模型时缓存本来就要作废：重新生成完整索引，之前的变化并进去，不再单独通知。 */
    @Test
    void resetOrContextChangeRegeneratesWithEverything() {
        storeGlobal("fact-a", "发布走蓝绿部署");
        manager.refreshMemoryIndex(BUDGET);

        manager.storeFact("回答一律用中文", "global");
        manager.resetMemoryIndex();
        MemoryIndexSnapshot.Refresh afterReset = manager.refreshMemoryIndex(BUDGET);
        assertTrue(afterReset.index().contains("回答一律用中文"), afterReset.index());
        assertFalse(afterReset.hasNotice());

        manager.storeFact("用户是 Java 后端开发", "global");
        manager.applyContextProfile(ContextProfile.custom(200_000, 32768));
        MemoryIndexSnapshot.Refresh afterModelSwitch = manager.refreshMemoryIndex(BUDGET);
        assertTrue(afterModelSwitch.index().contains("用户是 Java 后端开发"), afterModelSwitch.index());
        assertFalse(afterModelSwitch.hasNotice());
    }

    /** 创建时间放在很久以前：冲突更新记的是「现在」，保证更新时间一定晚于原来的。 */
    private void storeGlobal(String id, String content) {
        longTerm.store(new MemoryEntry(id, content, MemoryEntry.MemoryType.PROJECT, LONG_AGO,
                Map.of("scope", "global"), 10));
    }
}

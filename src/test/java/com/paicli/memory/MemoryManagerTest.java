package com.paicli.memory;

import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryManagerTest {

    @TempDir
    Path tempDir;

    /**
     * 长期记忆只在明确要求时清空，不随 /clear 一起没。
     */
    @Test
    void shouldClearLongTermMemoryOnlyWhenExplicitlyRequested() {
        LongTermMemory longTermMemory = new LongTermMemory(tempDir.toFile());
        MemoryManager memoryManager = new MemoryManager(new StubGLMClient(List.of()), 32768, 128000, longTermMemory);

        memoryManager.storeFact("用户偏好使用中文交流");
        memoryManager.storeFact("项目路径: /tmp/demo");
        assertEquals(2, longTermMemory.size());

        memoryManager.clearLongTerm();

        assertEquals(0, longTermMemory.size());
    }

    /**
     * 默认按项目作用域保存事实。
     */
    @Test
    void shouldStoreProjectScopedFactsByDefault() {
        LongTermMemory longTermMemory = new LongTermMemory(tempDir.toFile());
        MemoryManager memoryManager = new MemoryManager(new StubGLMClient(List.of()), 32768, 128000, longTermMemory);
        memoryManager.setProjectPath("/repo/current");

        memoryManager.storeFact("当前项目使用 Java 17");
        memoryManager.storeFact("默认用中文回答", "global");

        MemoryEntry projectEntry = longTermMemory.search("Java", 5, memoryManager.getCurrentProject()).get(0);
        assertEquals("project", projectEntry.getMetadata().get("scope"));
        assertTrue(projectEntry.getMetadata().get("project").endsWith("/repo/current"));
        assertEquals("global", longTermMemory.search("中文", 5).get(0).getMetadata().get("scope"));
    }

    /**
     * 检索只覆盖当前项目与全局，不串其它项目。
     */
    @Test
    void shouldSearchOnlyCurrentProjectAndGlobalFacts() {
        LongTermMemory longTermMemory = new LongTermMemory(tempDir.toFile());
        MemoryManager memoryManager = new MemoryManager(new StubGLMClient(List.of()), 32768, 128000, longTermMemory);
        memoryManager.setProjectPath("/repo/current");
        longTermMemory.store(new MemoryEntry("current", "当前项目使用 Java 17", MemoryEntry.MemoryType.PROJECT,
                java.util.Map.of("scope", "project", "project", memoryManager.getCurrentProject()), 10));
        longTermMemory.store(new MemoryEntry("other", "其他项目使用 Java 8", MemoryEntry.MemoryType.PROJECT,
                java.util.Map.of("scope", "project", "project", "/repo/other"), 10));

        List<MemoryEntry> results = memoryManager.searchLongTerm("Java", 10);

        assertEquals(1, results.size());
        assertEquals("current", results.get(0).getId());
    }

    /**
     * 压缩触发比例对所有模型统一适用，没有按模型分档。
     */
    @Test
    void compressionTriggerRatioAppliesToAllModelsUniformly() {
        // 验证：长 window 模型也使用自动压缩阈值，没有"长模式不压缩"的二元开关
        // 显式指定 200K 窗口的模型，不跟随默认模型（已换成 1M 窗口的 glm-5.3）
        MemoryManager memoryManager = new MemoryManager(new GLMClient("test-key", "glm-5.1"));

        assertEquals(0.90, memoryManager.getContextProfile().compressionTriggerRatio(), 0.001);
        assertEquals(200000, memoryManager.getTokenBudget().getContextWindow());
        assertEquals(180000, memoryManager.getContextProfile().compressionTriggerTokens());
    }

    /**
     * 模型存一条和已有记忆只差一个值的新说法、又没表态时，不写入，把旧条目列回去；
     * 它带上 replaces 再调一次，旧条目原地更新，旧说法留档。这是 save_memory 冲突更新的主流程。
     */
    @Test
    void toolSaveHoldsSimilarFactUntilModelSaysWhichOneItReplaces() {
        MemoryManager memoryManager = managerFor("/repo/current");
        MemoryManager.SaveOutcome first = memoryManager.storeFact("当前项目必须使用Java17构建");
        String oldId = first.entry().getId();

        String held = memoryManager.saveFromTool("当前项目必须使用Java21构建", null, null, null, null);

        assertTrue(held.startsWith("没有保存"), held);
        assertTrue(held.contains("`" + oldId + "`"), held);
        assertTrue(held.contains("replaces=none"), held);
        assertEquals(1, memoryManager.getLongTermMemory().size());

        String updated = memoryManager.saveFromTool("当前项目必须使用Java21构建", null, null, null, oldId);

        assertTrue(updated.contains("已更新长期记忆"), updated);
        assertTrue(updated.contains("当前项目必须使用Java17构建"), "回显里要说清原来是什么: " + updated);
        MemoryEntry entry = memoryManager.getLongTermMemory().retrieve(oldId).orElseThrow();
        assertEquals("当前项目必须使用Java21构建", entry.getContent());
        assertEquals(List.of("当前项目必须使用Java17构建"),
                entry.getRevisions().stream().map(MemoryEntry.Revision::content).toList());
        assertEquals(1, memoryManager.getLongTermMemory().size());
    }

    /**
     * 模型判断是两件事，replaces=none 就照常新增。
     */
    @Test
    void replacesNoneSavesTheFactAsNew() {
        MemoryManager memoryManager = managerFor("/repo/current");
        memoryManager.storeFact("访问 yuque.com 时优先复用已登录的 Chrome 登录态");

        String result = memoryManager.saveFromTool("访问 github.com 时优先复用已登录的 Chrome 登录态",
                null, null, null, "none");

        assertTrue(result.startsWith("💾 已保存到长期记忆(project)"), result);
        assertEquals(2, memoryManager.getLongTermMemory().size());
    }

    /**
     * 重复保存要如实说「已有」，不能回一句「已保存」让模型和用户以为多存了一条。
     */
    @Test
    void duplicateToolSaveReportsTheExistingEntry() {
        MemoryManager memoryManager = managerFor("/repo/current");
        String id = memoryManager.storeFact("默认用中文回答", "global").entry().getId();

        String result = memoryManager.saveFromTool("默认用中文回答。", "global", null, null, null);

        assertTrue(result.contains("已有相同的内容 `" + id + "`"), result);
        assertEquals(1, memoryManager.getLongTermMemory().size());
    }

    /**
     * 更新时没给 scope / type 就沿用旧条目的：更新一条 global 偏好时漏写 scope，
     * 不能让它悄悄变成只有当前项目看得见。
     */
    @Test
    void replaceKeepsScopeAndTypeUnlessGiven() {
        MemoryManager memoryManager = managerFor("/repo/current");
        String id = memoryManager.storeFact("默认用中文回答", "global", null, "user").entry().getId();

        memoryManager.replaceFact(List.of(id), "默认用英文回答", null, null, null);
        MemoryEntry inherited = memoryManager.getLongTermMemory().retrieve(id).orElseThrow();
        assertEquals("global", LongTermMemory.scopeOf(inherited));
        assertEquals(MemoryEntry.MemoryType.USER, inherited.getType());
        assertNull(inherited.getMetadata().get("project"));

        memoryManager.replaceFact(List.of(id), "这个项目用英文回答", "project", null, "feedback");
        MemoryEntry moved = memoryManager.getLongTermMemory().retrieve(id).orElseThrow();
        assertEquals("project", LongTermMemory.scopeOf(moved));
        assertEquals(MemoryEntry.MemoryType.FEEDBACK, moved.getType());
        assertEquals(memoryManager.getCurrentProject(), moved.getMetadata().get("project"));
    }

    /**
     * 内容变了，旧摘要多半对不上：更新时没给新摘要就去掉，索引改按内容截断。
     */
    @Test
    void replaceDropsTheOldSummaryUnlessANewOneIsGiven() {
        MemoryManager memoryManager = managerFor("/repo/current");
        String id = memoryManager.storeFact("部署流程很长的一段说明", "project", "旧的部署流程", null).entry().getId();

        memoryManager.replaceFact(List.of(id), "部署改成金丝雀发布", null, null, null);
        assertFalse(memoryManager.getLongTermMemory().retrieve(id).orElseThrow().getMetadata().containsKey("summary"));

        memoryManager.replaceFact(List.of(id), "部署改成金丝雀发布，先放 5% 流量", null, "金丝雀发布流程", null);
        assertEquals("金丝雀发布流程",
                memoryManager.getLongTermMemory().retrieve(id).orElseThrow().getMetadata().get("summary"));
    }

    /**
     * 别的项目的记忆改不到：模型抄来的 id 对不上当前项目时什么都不动，并说清原因。
     */
    @Test
    void cannotReplaceAnotherProjectsMemory() {
        LongTermMemory longTermMemory = new LongTermMemory(tempDir.toFile());
        longTermMemory.store(new MemoryEntry("other", "其他项目使用 Java 8", MemoryEntry.MemoryType.PROJECT,
                Map.of("scope", "project", "project", "/repo/other"), 10));
        MemoryManager memoryManager = new MemoryManager(new StubGLMClient(List.of()), 32768, 128000, longTermMemory);
        memoryManager.setProjectPath("/repo/current");

        String result = memoryManager.saveFromTool("其他项目改用 Java 21", null, null, null, "other");

        assertTrue(result.startsWith("没有更新任何记忆"), result);
        assertEquals("其他项目使用 Java 8", longTermMemory.retrieve("other").orElseThrow().getContent());
    }

    /**
     * 用户 /save 不拦（人已经拿定主意），但要提示有相近的旧说法，并给出更新的命令。
     */
    @Test
    void userSaveStoresButPointsAtSimilarOldEntries() {
        MemoryManager memoryManager = managerFor("/repo/current");
        String oldId = memoryManager.storeFact("当前项目必须使用Java17构建").entry().getId();

        MemoryManager.SaveOutcome outcome = memoryManager.storeFact("当前项目必须使用Java21构建");

        assertEquals(MemoryManager.SaveOutcome.Status.SAVED, outcome.status());
        assertEquals(2, memoryManager.getLongTermMemory().size());
        assertTrue(outcome.forUser().contains("/save --replace " + oldId), outcome.forUser());
    }

    /**
     * replaces 的写法：none / new 表示新增；id 可以带模型从索引里照抄的反引号，逗号分隔多个。
     */
    @Test
    void parseReplacesAcceptsNoneAndBacktickedIds() {
        assertNull(MemoryManager.parseReplaces(null));
        assertNull(MemoryManager.parseReplaces("  "));
        assertEquals(List.of(), MemoryManager.parseReplaces("none"));
        assertEquals(List.of(), MemoryManager.parseReplaces("NEW"));
        assertEquals(List.of("fact-a", "fact-b"), MemoryManager.parseReplaces("`fact-a`, fact-b,,fact-a"));
    }

    /**
     * recall_memory 的全文结果带日期和旧说法：用户问「之前定的是什么」时答得上。
     */
    @Test
    void recallShowsDateAndEarlierVersions() {
        LongTermMemory longTermMemory = new LongTermMemory(tempDir.toFile());
        longTermMemory.store(new MemoryEntry("java", "当前项目必须使用Java17构建", MemoryEntry.MemoryType.PROJECT,
                Instant.parse("2026-01-05T12:00:00Z"), Map.of("scope", "global"), 10));
        MemoryManager memoryManager = new MemoryManager(new StubGLMClient(List.of()), 32768, 128000, longTermMemory);
        memoryManager.replaceFact(List.of("java"), "当前项目必须使用Java21构建", null, null, null);

        String recalled = memoryManager.recallTextByIds(List.of("java"));

        assertTrue(recalled.contains("[global · " + MemoryEntry.formatDate(Instant.now()) + "]"), recalled);
        assertTrue(recalled.contains("2026-01-05: 当前项目必须使用Java17构建"), recalled);
    }

    private MemoryManager managerFor(String projectPath) {
        LongTermMemory longTermMemory = new LongTermMemory(tempDir.toFile());
        MemoryManager memoryManager = new MemoryManager(new StubGLMClient(List.of()), 32768, 128000, longTermMemory);
        memoryManager.setProjectPath(projectPath);
        return memoryManager;
    }

    private static final class StubGLMClient extends GLMClient {
        private final Queue<ChatResponse> responses;

        private StubGLMClient(List<ChatResponse> responses) {
            super("test-key");
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
        }
    }
}

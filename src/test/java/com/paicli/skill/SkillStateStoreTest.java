package com.paicli.skill;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SkillStateStoreTest {

    /**
     * 状态文件不存在时视为全部启用。
     */
    @Test
    void returnsEmptyDisabledWhenFileMissing(@TempDir Path tempDir) {
        SkillStateStore store = new SkillStateStore(tempDir.resolve("skills.json"));
        assertTrue(store.disabled().isEmpty());
    }

    /**
     * 禁用列表持久化。
     */
    @Test
    void persistsDisabledList(@TempDir Path tempDir) {
        Path file = tempDir.resolve("skills.json");
        SkillStateStore store = new SkillStateStore(file);

        store.disable("web-access");
        store.disable("verbose-debug");

        SkillStateStore reload = new SkillStateStore(file);
        Set<String> disabled = reload.disabled();
        assertEquals(2, disabled.size());
        assertTrue(disabled.contains("web-access"));
        assertTrue(disabled.contains("verbose-debug"));
    }

    /**
     * 启用会把 skill 从禁用列表移除。
     */
    @Test
    void enableRemovesFromDisabled(@TempDir Path tempDir) {
        Path file = tempDir.resolve("skills.json");
        SkillStateStore store = new SkillStateStore(file);
        store.disable("a");
        store.disable("b");
        store.enable("a");

        Set<String> disabled = new SkillStateStore(file).disabled();
        assertEquals(Set.of("b"), disabled);
    }

    /**
     * 文件损坏时按空处理，不崩溃。
     * 状态文件坏了顶多是全部启用，不该让 CLI 起不来。
     */
    @Test
    void treatsCorruptFileAsEmpty(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("skills.json");
        Files.writeString(file, "not json {{");
        SkillStateStore store = new SkillStateStore(file);
        assertTrue(store.disabled().isEmpty());
    }
}

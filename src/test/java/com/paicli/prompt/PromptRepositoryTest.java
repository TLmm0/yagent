package com.paicli.prompt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PromptRepositoryTest {
    @TempDir
    Path tempDir;

    @Test
    void insertedTextIsNotInterpretedAsTemplateOrFormatSyntax() {
        String data = "{{retentionRules}} {{unknown}} 100% $1 C:\\work\\repo\n下一行";
        String prompt = PromptRepository.renderBuiltinRequired("memory/summary.md", Map.of(
                "retentionRules", "保留率 100%，原样保留 {{conversation}}。",
                "conversation", data));

        assertTrue(prompt.contains("保留率 100%，原样保留 {{conversation}}。"));
        assertTrue(prompt.contains("=== 待压缩的对话 ===\n" + data + "\n"));
        assertFalse(prompt.contains("%s"));
    }

    @Test
    void repeatedVariablesAreReplacedInEveryTemplatePosition() {
        String prompt = PromptRepository.renderBuiltinRequired("memory/map.md", Map.of(
                "retentionRules", "保留要求\n", "part", "2", "total", "3", "conversation", "原文"));

        assertTrue(prompt.contains("第 2 部分（共 3 部分）"));
        assertTrue(prompt.contains("第 2/3 部分）"));
        assertTrue(prompt.contains("第 2/3 部分，结束）"));
        assertFalse(prompt.contains("{{"));
    }

    @Test
    void missingVariablesAndResourcesFailWithTheirNames() {
        IllegalArgumentException missingVariable = assertThrows(IllegalArgumentException.class,
                () -> PromptRepository.renderBuiltinRequired("plan/request.md", Map.of()));
        assertTrue(missingVariable.getMessage().contains("planningInstruction"));
        assertTrue(missingVariable.getMessage().contains("plan/request.md"));

        IllegalStateException missingResource = assertThrows(IllegalStateException.class,
                () -> PromptRepository.loadBuiltinRequired("missing.md"));
        assertTrue(missingResource.getMessage().contains("missing.md"));
        assertThrows(IllegalArgumentException.class,
                () -> PromptRepository.loadBuiltinRequired("../base.md"));
    }

    @Test
    void builtinLoaderPreservesWhitespaceAndDoesNotReadOverrides() throws Exception {
        Path user = tempDir.resolve("user");
        Path project = tempDir.resolve("project");
        Files.createDirectories(user.resolve("agent/completion"));
        Files.createDirectories(project.resolve("agent/completion"));
        String path = "agent/completion/origin.md";
        Files.writeString(user.resolve(path), "用户覆盖");
        Files.writeString(project.resolve(path), "项目覆盖");

        assertEquals("项目覆盖", new PromptRepository(user, project).loadRequired(path));
        String builtin = PromptRepository.loadBuiltinRequired(path);
        assertTrue(builtin.startsWith("（收尾检查："));
        assertTrue(builtin.endsWith("\n"), "该换行隔开来源说明和实际指令，不能被 trim 掉");
    }
}

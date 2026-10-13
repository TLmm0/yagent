package com.paicli.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectMemoryInitializerTest {

    @TempDir
    Path tempDir;

    /**
     * 生成简洁的项目记忆 PAI.md。
     */
    @Test
    void generatesConcisePaiCliProjectMemory() throws Exception {
        Files.writeString(tempDir.resolve("README.md"), "# PaiCLI\n\nJava Agent CLI");
        Files.writeString(tempDir.resolve("AGENTS.md"), "项目名：PaiCLI\n改命令入口要联动");
        Files.writeString(tempDir.resolve("pom.xml"), "<project></project>");

        ProjectMemoryInitializer.InitResult result = ProjectMemoryInitializer.initialize(tempDir, false);

        String content = Files.readString(tempDir.resolve("PAI.md"));
        assertTrue(result.written());
        assertTrue(content.contains("# PAI.md"));
        assertTrue(content.contains("yagent 是面向商业使用的 Java Agent CLI 产品"));
        assertTrue(content.contains("mvn test -Pquick"));
        assertTrue(content.contains("不要为某个模式创建孤立能力"));
        assertTrue(content.lines().count() < 45, content);
    }

    /**
     * 不带 --force 时不覆盖已有文件。
     * PAI.md 里通常有人工编辑的团队约定，误覆盖代价高。
     */
    @Test
    void doesNotOverwriteExistingFileWithoutForce() throws Exception {
        Files.writeString(tempDir.resolve("PAI.md"), "existing");

        ProjectMemoryInitializer.InitResult result = ProjectMemoryInitializer.initialize(tempDir, false);

        assertFalse(result.written());
        assertTrue(Files.readString(tempDir.resolve("PAI.md")).equals("existing"));
    }

    /**
     * 带 --force 时覆盖。
     */
    @Test
    void forceOverwritesExistingFile() throws Exception {
        Files.writeString(tempDir.resolve("README.md"), "# PaiCLI\n");
        Files.writeString(tempDir.resolve("PAI.md"), "existing");

        ProjectMemoryInitializer.InitResult result = ProjectMemoryInitializer.initialize(tempDir, true);

        assertTrue(result.written());
        assertTrue(Files.readString(tempDir.resolve("PAI.md")).contains("# PAI.md"));
    }
}

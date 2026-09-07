package com.paicli.lsp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LspManagerTest {

    /**
     * 写文件后收集 Java 语法诊断。
     * 让模型在下一轮就看到自己刚写出的语法错误，不用等编译。
     */
    @Test
    void collectsJavaSyntaxDiagnosticsAfterEdit(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("Broken.java");
        Files.writeString(file, "class Broken {");
        LspManager manager = new LspManager(tempDir.toString());

        manager.runPostEditLspHook("Broken.java", file);

        LspDiagnosticReport report = manager.flushPendingDiagnostics();
        assertFalse(report.isEmpty());
        assertTrue(report.promptText().contains("[LSP 诊断注入]"));
        assertTrue(report.promptText().contains("Broken.java"));
        assertTrue(report.promptText().contains("[error]"));
    }

    /**
     * 文件修好后诊断清空，不残留旧报错。
     */
    @Test
    void clearsDiagnosticsWhenFileBecomesValid(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("Fixed.java");
        LspManager manager = new LspManager(tempDir.toString());

        Files.writeString(file, "class Fixed {");
        manager.runPostEditLspHook("Fixed.java", file);
        assertFalse(manager.pendingDiagnosticsSnapshot().isEmpty());

        Files.writeString(file, "class Fixed {}");
        manager.runPostEditLspHook("Fixed.java", file);

        assertTrue(manager.flushPendingDiagnostics().isEmpty());
    }
}

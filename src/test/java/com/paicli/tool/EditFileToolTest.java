package com.paicli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * edit_file：按原文精确替换，不用为改几行重写整个文件。
 *
 * <p>守的是替换本身的规矩：只出现一次才替换；找不到、不唯一、越界时文件原样不动；
 * CRLF 文件保持原来的换行；同一批里改同一个文件的多个调用按顺序生效。</p>
 */
class EditFileToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private Path project;
    private String previousAuditDir;

    @BeforeEach
    void isolateAuditLog() throws Exception {
        // 审计默认写 ~/.paicli/audit，测试里改到临时目录，免得往真实审计日志里掺测试记录
        previousAuditDir = System.getProperty("paicli.audit.dir");
        System.setProperty("paicli.audit.dir", tempDir.resolve("audit").toString());
        project = Files.createDirectories(tempDir.resolve("project"));
    }

    @AfterEach
    void restoreAuditLog() {
        if (previousAuditDir == null) {
            System.clearProperty("paicli.audit.dir");
        } else {
            System.setProperty("paicli.audit.dir", previousAuditDir);
        }
    }

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        return registry;
    }

    private static String edit(String path, String oldString, String newString) {
        return editArgs(path, oldString, newString, false);
    }

    private static String editArgs(String path, String oldString, String newString, boolean replaceAll) {
        ObjectNode node = MAPPER.createObjectNode()
                .put("path", path)
                .put("old_string", oldString)
                .put("new_string", newString);
        if (replaceAll) {
            node.put("replace_all", true);
        }
        return node.toString();
    }

    private Path write(String name, String content) throws Exception {
        Path file = project.resolve(name);
        Files.writeString(file, content);
        return file;
    }

    @Test
    void replacesTheOnlyOccurrenceAndLeavesTheRestUntouched() throws Exception {
        Path file = write("A.java", "class A {\n    int x = 1;\n    int y = 2;\n}\n");

        String result = registry().executeTool("edit_file", edit("A.java", "    int x = 1;", "    int x = 42;"));

        assertTrue(result.startsWith("文件已修改: A.java"), result);
        assertTrue(result.contains("    2 |     int x = 42;"), "回显改动处，格式和 read_file 一致：" + result);
        assertEquals("class A {\n    int x = 42;\n    int y = 2;\n}\n", Files.readString(file));
    }

    @Test
    void snippetShowsTheEditedLinesWithContext() throws Exception {
        String content = IntStream.rangeClosed(1, 100)
                .mapToObj(i -> "line" + i)
                .collect(Collectors.joining("\n", "", "\n"));
        write("long.txt", content);

        String result = registry().executeTool("edit_file", edit("long.txt", "line50\n", "changed50\n"));

        assertTrue(result.contains("第 47-53 行"), result);
        assertTrue(result.contains("   50 | changed50"), result);
        assertFalse(result.contains("   46 | "), "只回显改动处附近，不是整个文件：" + result);
    }

    @Test
    void missingOldStringFailsAndLeavesFileUnchanged() throws Exception {
        String original = "int a = 1;\n";
        Path file = write("B.java", original);
        ToolRegistry registry = registry();

        ToolRegistry.ToolExecutionResult result = registry.executeTools(List.of(
                new ToolRegistry.ToolInvocation("1", "edit_file", edit("B.java", "int b = 2;", "int b = 3;")))).get(0);

        assertTrue(result.result().startsWith("修改文件失败"), result.result());
        assertTrue(result.result().contains("没有找到"), result.result());
        assertFalse(result.successful(), "找不到要改的原文必须记为失败，不能当成功");
        assertEquals(original, Files.readString(file));
    }

    /** 出现多次时改哪一处只能靠猜，猜错了改的是别处的同名代码，所以必须拒绝并指出在哪几行。 */
    @Test
    void ambiguousOldStringIsRejectedWithLineNumbers() throws Exception {
        String original = "a\nfoo\nb\nfoo\n";
        Path file = write("dup.txt", original);

        String result = registry().executeTool("edit_file", edit("dup.txt", "foo", "bar"));

        assertTrue(result.startsWith("修改文件失败"), result);
        assertTrue(result.contains("出现了 2 次"), result);
        assertTrue(result.contains("第 2、4 行"), result);
        assertEquals(original, Files.readString(file));
    }

    @Test
    void replaceAllReplacesEveryOccurrence() throws Exception {
        Path file = write("dup.txt", "a\nfoo\nb\nfoo\n");

        String result = registry().executeTool("edit_file", editArgs("dup.txt", "foo", "bar", true));

        assertTrue(result.contains("共替换 2 处"), result);
        assertEquals("a\nbar\nb\nbar\n", Files.readString(file));
    }

    /** read_file 读出来的原文没有 \r，CRLF 文件照样要能改，而且改完还是 CRLF。 */
    @Test
    void crlfFileMatchesLfOldStringAndKeepsItsLineEndings() throws Exception {
        Path file = write("win.txt", "line1\r\nline2\r\nline3\r\n");

        String result = registry().executeTool("edit_file", edit("win.txt", "line1\nline2", "line1\nadded\nline2"));

        assertTrue(result.startsWith("文件已修改"), result);
        assertEquals("line1\r\nadded\r\nline2\r\nline3\r\n", Files.readString(file));
    }

    @Test
    void lineNumberPrefixFromReadFileGetsASpecificHint() throws Exception {
        write("C.java", "int a = 1;\n");

        String result = registry().executeTool("edit_file", edit("C.java", "    1 | int a = 1;", "int a = 2;"));

        assertTrue(result.startsWith("修改文件失败"), result);
        assertTrue(result.contains("行号前缀"), result);
    }

    @Test
    void pathOutsideProjectIsDeniedByPolicy() throws Exception {
        Path outside = Files.writeString(tempDir.resolve("outside.txt"), "secret");

        String result = registry().executeTool("edit_file", edit("../outside.txt", "secret", "changed"));

        assertTrue(result.startsWith("🛡️ 策略拒绝"), result);
        assertEquals("secret", Files.readString(outside));
    }

    @Test
    void newFilesAndEmptyOldStringAreLeftToWriteFile() {
        ToolRegistry registry = registry();

        String missing = registry.executeTool("edit_file", edit("New.java", "x", "y"));
        String empty = registry.executeTool("edit_file", edit("New.java", "", "class New {}"));

        assertTrue(missing.startsWith("修改文件失败") && missing.contains("write_file"), missing);
        assertTrue(empty.startsWith("修改文件失败") && empty.contains("write_file"), empty);
        assertFalse(Files.exists(project.resolve("New.java")));
    }

    @Test
    void identicalOldAndNewStringIsRejected() throws Exception {
        write("D.txt", "same\n");

        String result = registry().executeTool("edit_file", edit("D.txt", "same", "same"));

        assertTrue(result.startsWith("修改文件失败"), result);
    }

    /**
     * 模型常在一轮里对同一个文件发多个 edit_file。并行执行时它们都基于旧内容修改，
     * 后写的覆盖先写的、两次却都报成功；后一处依赖前一处时还会找不到原文。必须按原顺序逐个执行。
     */
    @Test
    void editsToTheSameFileInOneBatchApplyInOrder() throws Exception {
        Path file = write("seq.txt", "x\nalpha\nbeta\n");

        List<ToolRegistry.ToolExecutionResult> results = registry().executeTools(List.of(
                new ToolRegistry.ToolInvocation("1", "edit_file", edit("seq.txt", "x\n", "y\n")),
                new ToolRegistry.ToolInvocation("2", "edit_file", edit("seq.txt", "y\n", "z\n")),
                new ToolRegistry.ToolInvocation("3", "edit_file", edit("seq.txt", "alpha", "ALPHA")),
                new ToolRegistry.ToolInvocation("4", "edit_file", edit("seq.txt", "beta", "BETA"))));

        for (ToolRegistry.ToolExecutionResult result : results) {
            assertTrue(result.successful(), result.id() + ": " + result.result());
        }
        assertEquals("z\nALPHA\nBETA\n", Files.readString(file));
    }

    /**
     * 只有一个写入、其余是读或命令时也要串行：edit_file 和 mvn test 并行，测试跑的是旧代码。
     * 用回调所在线程判断：串行在调用方线程上跑，并行在 paicli-tool-executor 线程池里跑。
     */
    @Test
    void singleWriteInBatchRunsWholeBatchInOrder() throws Exception {
        write("mix.txt", "old\n");
        List<String> threads = new ArrayList<>();

        List<ToolRegistry.ToolExecutionResult> results = registry().executeTools(List.of(
                new ToolRegistry.ToolInvocation("1", "edit_file", edit("mix.txt", "old", "new")),
                new ToolRegistry.ToolInvocation("2", "read_file", "{\"path\":\"mix.txt\"}")),
                result -> threads.add(Thread.currentThread().getName()));

        assertEquals(List.of(Thread.currentThread().getName(), Thread.currentThread().getName()), threads);
        assertTrue(results.get(1).result().contains("new"), results.get(1).result());
    }

    @Test
    void observerSeesContentBeforeAndAfterTheEdit() throws Exception {
        write("E.txt", "old\n");
        ToolRegistry registry = registry();
        List<String[]> seen = new ArrayList<>();
        registry.setWriteFileObserver((path, beforeAfter) ->
                seen.add(new String[]{path, beforeAfter[0], beforeAfter[1]}));

        registry.executeTool("edit_file", edit("E.txt", "old", "new"));

        assertEquals(1, seen.size());
        assertEquals("E.txt", seen.get(0)[0]);
        assertEquals("old\n", seen.get(0)[1]);
        assertEquals("new\n", seen.get(0)[2]);
    }

    @Test
    void schemaRequiresPathOldAndNewStringButNotReplaceAll() {
        LlmClient.Tool tool = registry().getToolDefinitions().stream()
                .filter(t -> "edit_file".equals(t.name()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("edit_file 没有注册"));
        JsonNode parameters = tool.parameters();

        assertEquals("boolean", parameters.path("properties").path("replace_all").path("type").asText());
        List<String> required = new ArrayList<>();
        parameters.path("required").forEach(node -> required.add(node.asText()));
        assertEquals(List.of("path", "old_string", "new_string"), required);
    }
}

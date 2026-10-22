package com.paicli.eval.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paicli.llm.LlmClient.Message;
import com.paicli.llm.LlmClient.ToolCall;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 压缩评测场景的剧本工具：按顺序拼出一段带工具调用的会话。各场景只写剧情和事实，
 * 拼消息、读真实源文件当填充的部分共用这里（从 {@link CompactionScenario} 抽出来，行为逐字不变）。
 */
abstract class ScriptedSession {

    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int FILLER_MIN_CHARS = 2_000;

    final Path repoRoot;
    /** 每处探索读多少倍的文件。剧情和事实不变，只把会话拉长，事实跟着均匀散开。 */
    final int fillerScale;
    final List<Message> history = new ArrayList<>();
    private final List<Path> fillerPool;
    private final String[] fillerThoughts;
    private int fillerCursor;
    private int callSeq;

    ScriptedSession(Path repoRoot, int fillerScale, String[] fillerThoughts) {
        this.repoRoot = repoRoot;
        this.fillerScale = Math.max(1, fillerScale);
        this.fillerPool = fillerPool(repoRoot);
        this.fillerThoughts = fillerThoughts;
    }

    /** 按剧情把整段会话拼进 {@link #history}。 */
    abstract void build();

    // ------------------------------------------------------------------ 拼消息

    void user(String text) {
        history.add(Message.user(text));
    }

    void reply(String text) {
        history.add(Message.assistant(text));
    }

    void step(String thought, String tool, ObjectNode args, String result) {
        String id = "call_" + (++callSeq);
        history.add(Message.assistant(thought, List.of(new ToolCall(id, tool, args.toString()))));
        history.add(Message.tool(id, result));
    }

    void read(String thought, String relPath) {
        read(thought, relPath, readRepoFile(relPath));
    }

    void read(String thought, String relPath, String content) {
        step(thought, "read_file", MAPPER.createObjectNode().put("path", relPath), numbered(relPath, content));
    }

    void write(String thought, String relPath, String content) {
        long lines = content.lines().count();
        step(thought, "write_file", MAPPER.createObjectNode().put("path", relPath).put("content", content),
                "已写入 " + relPath + "（" + lines + " 行）");
    }

    void run(String thought, String command, String output) {
        step(thought, "execute_command", MAPPER.createObjectNode().put("command", command), output);
    }

    void grep(String thought, String pattern, String dir) {
        step(thought, "grep_code", MAPPER.createObjectNode().put("pattern", pattern).put("path", dir),
                grepRepo(pattern, dir));
    }

    /** 和任务沾边的探索：读几个真实源文件。决定了原文的体量，也就决定了事实落在 6 万字符的哪一边。 */
    void explore(int files) {
        for (int i = 0; i < files * fillerScale; i++) {
            Path file = fillerPool.isEmpty() ? null : fillerPool.get(fillerCursor++ % fillerPool.size());
            String rel = file == null ? "src/main/java/Placeholder" + i + ".java"
                    : repoRoot.relativize(file).toString().replace('\\', '/');
            String name = rel.substring(rel.lastIndexOf('/') + 1);
            read(String.format(fillerThoughts[(fillerCursor + i) % fillerThoughts.length], name), rel);
        }
    }

    // ------------------------------------------------------------------ 工具结果

    private String readRepoFile(String relPath) {
        try {
            return Files.readString(repoRoot.resolve(relPath), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return placeholderSource(relPath);
        }
    }

    private static String numbered(String relPath, String content) {
        List<String> lines = content.lines().toList();
        StringBuilder sb = new StringBuilder();
        sb.append(relPath).append("（第 1-").append(lines.size()).append(" 行，共 ").append(lines.size()).append(" 行）\n");
        for (int i = 0; i < lines.size(); i++) {
            sb.append(String.format("%5d| %s%n", i + 1, lines.get(i)));
        }
        return sb.toString();
    }

    private String grepRepo(String pattern, String dir) {
        StringBuilder sb = new StringBuilder();
        int hits = 0;
        try (Stream<Path> files = Files.walk(repoRoot.resolve(dir))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size() && hits < 40; i++) {
                    if (lines.get(i).contains(pattern)) {
                        sb.append(repoRoot.relativize(file).toString().replace('\\', '/'))
                                .append(':').append(i + 1).append(": ").append(lines.get(i).trim()).append('\n');
                        hits++;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return "（" + dir + " 下没有找到 " + pattern + "）";
        }
        return hits == 0 ? "（没有匹配）" : hits + " 处匹配：\n" + sb;
    }

    private static List<Path> fillerPool(Path repoRoot) {
        Path main = repoRoot.resolve("src/main/java/com/paicli");
        if (!Files.isDirectory(main)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(main)) {
            return files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> {
                        try {
                            return Files.size(p) > FILLER_MIN_CHARS * 2L;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String placeholderSource(String relPath) {
        StringBuilder sb = new StringBuilder("// ").append(relPath).append('\n');
        for (int i = 0; sb.length() < FILLER_MIN_CHARS * 2; i++) {
            sb.append("    private static final String FIELD_").append(i).append(" = \"value-").append(i).append("\";\n");
        }
        return sb.toString();
    }

    static String surefireFailure(String testPackage, String testClass, String method, int line, String message,
                                  String totals) {
        return "[INFO] Scanning for projects...\n"
                + "[INFO] Building paicli 1.0-SNAPSHOT\n"
                + "[INFO] -------------------------------------------------------\n"
                + "[INFO]  T E S T S\n"
                + "[INFO] -------------------------------------------------------\n"
                + "[ERROR] Tests run: 1, Failures: 1 -- in " + testPackage + "." + testClass + "\n"
                + "[ERROR] " + testPackage + "." + testClass + "." + method + " -- Time elapsed: 0.031 s <<< FAILURE!\n"
                + "org.opentest4j.AssertionFailedError: " + message + "\n"
                + "\tat " + testPackage + "." + testClass + "." + method + "(" + testClass + ".java:" + line + ")\n"
                + "[INFO] Results:\n"
                + "[ERROR] Failures: \n"
                + "[ERROR]   " + testClass + "." + method + ":" + line + " " + message + "\n"
                + "[ERROR] " + totals + "\n"
                + "[INFO] BUILD FAILURE\n";
    }

    static String surefireSuccess(String totals) {
        return "[INFO] -------------------------------------------------------\n"
                + "[INFO]  T E S T S\n"
                + "[INFO] -------------------------------------------------------\n"
                + "[INFO] Results:\n"
                + "[INFO] " + totals + "\n"
                + "[INFO] BUILD SUCCESS\n";
    }
}

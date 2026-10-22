package com.paicli.prompt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PromptRepository {
    private static final String RESOURCE_PREFIX = "prompts/";
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{([a-zA-Z][a-zA-Z0-9_]*)}}");
    private static final PromptRepository BUILTIN = new PromptRepository(null, null);

    private final Path userPromptsDir;
    private final Path projectPromptsDir;
    private final ClassLoader classLoader;

    public PromptRepository(Path userPromptsDir, Path projectPromptsDir) {
        this(userPromptsDir, projectPromptsDir, PromptRepository.class.getClassLoader());
    }

    PromptRepository(Path userPromptsDir, Path projectPromptsDir, ClassLoader classLoader) {
        this.userPromptsDir = userPromptsDir;
        this.projectPromptsDir = projectPromptsDir;
        this.classLoader = Objects.requireNonNull(classLoader);
    }

    public static PromptRepository createDefault() {
        Path home = Path.of(System.getProperty("user.home"), ".paicli", "prompts");
        Path project = Path.of(".paicli", "prompts").toAbsolutePath().normalize();
        return new PromptRepository(home, project);
    }

    public String loadRequired(String relativePath) {
        String normalized = normalize(relativePath);
        String content = loadBuiltin(normalized);
        content = overrideIfPresent(userPromptsDir, normalized, content);
        content = overrideIfPresent(projectPromptsDir, normalized, content);
        if (content == null || content.isBlank()) {
            throw new IllegalStateException("Prompt resource missing: " + normalized);
        }
        return content.trim();
    }

    /**
     * 读取原来写在 Java 中的内部指令：只读 jar 内置资源，保留空白，不扩大用户/项目覆盖范围。
     * 缺失时直接报出路径，不能静默用空提示词继续。
     */
    public static String loadBuiltinRequired(String relativePath) {
        String normalized = normalize(relativePath);
        String content = BUILTIN.loadBuiltin(normalized);
        if (content == null || content.isBlank()) {
            throw new IllegalStateException("Prompt resource missing: " + normalized);
        }
        return content;
    }

    /**
     * 只替换模板原文中的命名变量。插入的用户输入、工具结果或共用规则不再解析，
     * 所以其中的百分号、反斜杠、美元符号和 {{...}} 都保留原样。
     */
    public static String renderBuiltinRequired(String relativePath, Map<String, String> variables) {
        String template = loadBuiltinRequired(relativePath);
        Matcher matcher = VARIABLE.matcher(template);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            String value = variables.get(key);
            if (value == null) {
                throw new IllegalArgumentException("Missing prompt variable '" + key + "' in " + relativePath);
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private String loadBuiltin(String relativePath) {
        try (InputStream in = classLoader.getResourceAsStream(RESOURCE_PREFIX + relativePath)) {
            if (in == null) {
                return null;
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read prompt resource: " + relativePath, e);
        }
    }

    private String overrideIfPresent(Path root, String relativePath, String fallback) {
        if (root == null) {
            return fallback;
        }
        Path override = root.resolve(relativePath).normalize();
        if (!override.startsWith(root.normalize()) || !Files.isRegularFile(override)) {
            return fallback;
        }
        try {
            return Files.readString(override, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read prompt override: " + override, e);
        }
    }

    private static String normalize(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("relativePath is blank");
        }
        String normalized = relativePath.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("..")) {
            throw new IllegalArgumentException("Invalid prompt path: " + relativePath);
        }
        return normalized;
    }
}

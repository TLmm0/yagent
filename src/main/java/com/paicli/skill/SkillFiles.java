package com.paicli.skill;

import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * skill 目录里除 SKILL.md 以外的文件（references/ 等）：渐进加载的第三层，用到才读。
 *
 * <p>为什么单独走 {@code load_skill(name, file)} 而不让模型用 read_file：read_file 被 PathGuard 限定在项目根之内，
 * 内置 skill 解压在 {@code ~/.paicli/skills-cache/}，用户级在 {@code ~/.paicli/skills/}，都在项目外，读不到；
 * 以前 SKILL.md 叫模型先 ls 再 read_file，照做必然被拒，只能退到要审批的 execute_command。
 * 这里不放宽 PathGuard，只允许读「这个 skill 自己目录里」的文件。</p>
 *
 * <p>边界按真实路径判：先拒绝绝对路径和 {@code ..}，再把目标和 skill 目录都展开符号链接后比前缀，
 * 防止 skill 目录里放一个指向外面的软链。</p>
 */
public final class SkillFiles {

    /** 单个文件最多交给模型这么多字符。内置的参考文件都在 5000 字以内，超过多半是放错了东西。 */
    static final int MAX_FILE_CHARS = 20_000;
    /** 正文末尾附带的文件清单最多列这么多条，再多就只给数量。 */
    static final int MAX_LISTED_FILES = 50;
    private static final int MAX_WALK_DEPTH = 6;

    private SkillFiles() {
    }

    /** skill 目录下除 SKILL.md 外的文件，相对路径、用 / 分隔、按字典序；隐藏文件（.version 之类）不列。 */
    public static List<String> list(Skill skill) {
        Path root = rootOf(skill);
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root, MAX_WALK_DEPTH)) {
            // 软链不列：读的时候按真实路径判边界，指向外面的会被拒，列出来只会让模型白调一次
            return walk.filter(path -> Files.isRegularFile(path) && !Files.isSymbolicLink(path))
                    .map(path -> relative(root, path))
                    .filter(rel -> !rel.equals("SKILL.md"))
                    .filter(rel -> !isHidden(rel))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * 拼在 SKILL.md 正文后面的文件清单，让模型不用先列目录就知道有哪些可读、怎么读。没有附带文件时返回空串。
     */
    public static String listingNote(Skill skill) {
        List<String> files = list(skill);
        if (files.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n---\n本 skill 附带的文件，用到时调 load_skill(name=\"").append(skill.name())
                .append("\", file=\"<下面的路径>\") 读取（read_file 读不到 skill 目录）：\n");
        int shown = Math.min(files.size(), MAX_LISTED_FILES);
        for (int i = 0; i < shown; i++) {
            sb.append("- ").append(files.get(i)).append('\n');
        }
        if (files.size() > shown) {
            sb.append("- ……另有 ").append(files.size() - shown).append(" 个文件未列出\n");
        }
        return sb.toString();
    }

    /**
     * 读 skill 目录里的一个文件。路径指向子目录时返回该目录下的文件清单。
     * 所有失败都返回说明文字而不是抛异常：结果直接交给模型，要让它知道下一步该怎么做。
     */
    public static String read(Skill skill, String relativePath) {
        Path root = rootOf(skill);
        if (root == null || !Files.isDirectory(root)) {
            return "load_skill 失败: skill '" + skill.name() + "' 没有可读的目录";
        }
        String requested = relativePath == null ? "" : relativePath.trim().replace('\\', '/');
        while (requested.startsWith("./")) {
            requested = requested.substring(2);
        }
        if (requested.isEmpty()) {
            return "load_skill 失败: file 不能为空；不传 file 是加载 SKILL.md 正文";
        }
        Path target;
        try {
            Path asPath = Path.of(requested);
            if (asPath.isAbsolute() || requested.startsWith("~")) {
                return outside(skill, requested);
            }
            target = root.resolve(asPath).normalize();
        } catch (InvalidPathException e) {
            return "load_skill 失败: 路径不合法: " + requested;
        }
        if (!target.startsWith(root)) {
            return outside(skill, requested);
        }
        if (!Files.exists(target)) {
            return "load_skill 失败: skill '" + skill.name() + "' 里没有 " + requested + availableHint(skill);
        }
        try {
            Path realRoot = root.toRealPath();
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                return outside(skill, requested);
            }
            if (Files.isDirectory(realTarget)) {
                return directoryListing(skill, root, target, requested);
            }
            String content = Files.readString(realTarget);
            String header = "📄 " + skill.name() + "/" + relative(root, target) + "\n\n";
            if (content.length() > MAX_FILE_CHARS) {
                return header + content.substring(0, MAX_FILE_CHARS)
                        + "\n\n...(文件超过 " + MAX_FILE_CHARS + " 字符，后面部分已截断)";
            }
            return header + content;
        } catch (MalformedInputException e) {
            return "load_skill 失败: " + requested + " 不是 UTF-8 文本文件";
        } catch (IOException e) {
            return "load_skill 失败: 读取 " + requested + " 出错: " + e.getMessage();
        }
    }

    private static String directoryListing(Skill skill, Path root, Path dir, String requested) {
        String dirRelative = relative(root, dir);
        String prefix = dirRelative.isEmpty() ? "" : dirRelative + "/";
        List<String> files = list(skill).stream()
                .filter(rel -> rel.startsWith(prefix))
                .toList();
        if (files.isEmpty()) {
            return "📁 " + skill.name() + "/" + requested + " 下没有文件";
        }
        StringBuilder sb = new StringBuilder("📁 " + skill.name() + "/" + requested
                + " 下的文件（用 file 参数读取其中一个）：\n");
        files.stream().limit(MAX_LISTED_FILES).forEach(rel -> sb.append("- ").append(rel).append('\n'));
        if (files.size() > MAX_LISTED_FILES) {
            sb.append("- ……另有 ").append(files.size() - MAX_LISTED_FILES).append(" 个文件未列出\n");
        }
        return sb.toString();
    }

    private static String outside(Skill skill, String requested) {
        return "load_skill 失败: 只能读 skill '" + skill.name() + "' 自己目录里的文件，路径要相对于 skill 目录"
                + "（例如 references/xxx.md），不能是绝对路径或用 .. 跳出去: " + requested;
    }

    private static String availableHint(Skill skill) {
        List<String> files = list(skill);
        if (files.isEmpty()) {
            return "；这个 skill 没有附带文件";
        }
        return "；可读的文件：" + String.join("、", files.stream().limit(MAX_LISTED_FILES).toList());
    }

    private static Path rootOf(Skill skill) {
        if (skill == null || skill.skillMdPath() == null) {
            return null;
        }
        return skill.skillMdPath().toAbsolutePath().normalize().getParent();
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static boolean isHidden(String relative) {
        for (String part : relative.split("/")) {
            if (part.startsWith(".")) {
                return true;
            }
        }
        return false;
    }
}

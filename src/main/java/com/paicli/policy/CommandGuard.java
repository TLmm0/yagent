package com.paicli.policy;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 命令快速拒绝：在 execute_command 进入 HITL 审批 / 真正调用 ProcessBuilder 之前的黑名单 fast-fail。
 *
 * 定位：辅助 HITL 而非主防线。黑名单是出名的反模式（永远列不全），但能拦住 LLM 容易踩的明显破坏性命令，
 * 减少 HITL 弹窗骚扰。真正的安全责任在 HITL 审批和用户判断。
 *
 * 设计取舍：
 * - 不做完整 shell 解析，只做正则模式匹配，够覆盖明显破坏性命令即可
 * - 命令替换段 $(...) 和反引号内的内容仍以原文存在，正则会一并扫描，不需要单独展开
 * - curl / git / 网络命令默认放行，只拦真正破坏性的（rm -rf 全盘、sudo、mkfs 等）
 */
public final class CommandGuard {

    // rm / find / chmod 共用的危险起点：/、~、$HOME、${HOME}，前面允许有一层引号。
    // 模型写 shell 习惯给变量加引号，只认裸写法时 find "$HOME"、rm -rf "$HOME" 整条漏过去——
    // 2026-10-19 评测里一道问项目内 home/ 的题就这样把用户主目录扫了 9 分钟
    //
    // 这三条按路径起点拦，起点下的子路径也拦（/tmp/xxx、~/.m2/… 都算），所以拒绝原因要照实说范围、给出下一步。
    // 原来写的是「全盘或用户目录」：2026-10-14 一轮会话里模型找 mvn、手动编译，find ~/.m2/…、rm -rf /tmp/…
    // 三次被拦，原因说的和实际拦的对不上，也没说该怎么办，模型只能一次次换写法试
    private static final String DANGEROUS_START = "[\"']?(/|~|\\$\\{?home)";

    private static final List<DenyRule> RULES = List.of(
            new DenyRule("禁止 sudo 提权",
                    Pattern.compile("(?i)\\bsudo\\b")),
            // rm 路径黑名单：匹配开头即可拦截，不强求路径结束边界。
            // /、~、/*、$HOME 是常见的"灾难性删除起点"，包括其作为前缀的所有子路径都拦掉，避免 LLM 误删根目录或用户目录。
            new DenyRule("rm -rf 不能用在以 /、~、$HOME 开头的路径上，其下的子路径（比如 /tmp/xxx）也一样。"
                    + "删项目里的文件用相对路径；临时目录不用删，换个新目录名或直接覆盖",
                    Pattern.compile("(?i)\\brm\\s+-[a-z]*r[a-z]*f[a-z]*\\s+" + DANGEROUS_START + "|" +
                            "\\brm\\s+-[a-z]*f[a-z]*r[a-z]*\\s+" + DANGEROUS_START)),
            new DenyRule("禁止 mkfs 格式化磁盘",
                    Pattern.compile("(?i)\\bmkfs(\\.|\\b)")),
            new DenyRule("禁止 dd 写入裸设备",
                    Pattern.compile("(?i)\\bdd\\b[^\\n]*\\bof=/dev/")),
            new DenyRule("识别为 fork bomb",
                    Pattern.compile(":\\(\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:")),
            new DenyRule("禁止 curl / wget 管道直接执行远端脚本",
                    Pattern.compile("(?i)\\b(curl|wget)\\b[^|\\n]*\\|\\s*(sh|bash|zsh|fish|ksh)\\b")),
            new DenyRule("find 不能从以 /、~、$HOME 开头的路径起扫，其下的子目录（比如 ~/.m2/…）也一样。"
                    + "查项目里的文件用相对路径（find . …）；确实要看项目外某个已知位置，用 ls 只列那一个目录",
                    Pattern.compile("(?i)\\bfind\\s+" + DANGEROUS_START)),
            new DenyRule("chmod -R 777 不能用在以 /、~、$HOME 开头的路径上，其下的子路径也一样。改项目里的文件权限用相对路径",
                    Pattern.compile("(?i)\\bchmod\\s+-R\\s+777\\s+" + DANGEROUS_START)),
            new DenyRule("禁止 shutdown / reboot / halt",
                    Pattern.compile("(?i)\\b(shutdown|reboot|halt|poweroff)\\b"))
    );

    private CommandGuard() {
    }

    /**
     * 校验命令是否安全。
     *
     * @return null 表示放行；非 null 字符串是拒绝原因，调用方包装成用户/LLM 可见的提示
     */
    public static String check(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        String normalized = command.replaceAll("\\s+", " ").trim();

        for (DenyRule rule : RULES) {
            if (rule.pattern().matcher(normalized).find()) {
                return rule.reason();
            }
        }
        return null;
    }

    private record DenyRule(String reason, Pattern pattern) {
    }
}

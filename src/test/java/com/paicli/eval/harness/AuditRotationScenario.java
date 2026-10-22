package com.paicli.eval.harness;

import com.paicli.eval.harness.CompactionScenario.Fact;
import com.paicli.eval.harness.CompactionScenario.Stage;
import com.paicli.llm.LlmClient.Message;

import java.nio.file.Path;
import java.util.List;

/**
 * 第二段压缩评测会话：给审计日志加按天滚动、保留期清理和敏感字段脱敏。11 轮用户消息、几十步工具调用，
 * 后面跟 3 轮最近对话。
 *
 * <p>2026-10-20 为检验第三版摘要提示词新写的。第三版是对着 {@link CompactionScenario} 里常丢的事实改的，
 * 再拿那段会话去测，分数涨了也说明不了提示词更好，所以这段会话不参与调提示词，只用来检验。</p>
 *
 * <p>和 {@link CompactionScenario} 不同，事实全写在剧本里（用户的话、agent 的回复、写死的命令输出），
 * 不从真实仓库 grep：代码怎么改都不会让参考事实过期。真实源文件只当填充。50 条事实前后半段各 25 条，
 * 覆盖用户约束、中途改过的决定（保留期 30 → 14 天、*** → [REDACTED]、类改名、清理时机、做完的待办）、
 * 边界条件、不采用的方案、验证结果、顺带问的问题、项目约定、已知问题、待办和下一步。
 * 每条事实的原话（{@link Fact#sourceMarker()}）在整段会话里只出现一次，由 {@code AuditRotationScenarioTest} 守着。</p>
 */
public final class AuditRotationScenario extends ScriptedSession {

    private static final String[] FILLER_THOUGHTS = {
            "再看一下 %s，确认它和审计日志的写入有没有关系。",
            "%s 里可能有可以参考的文件读写写法，读一下。",
            "确认 %s 有没有直接调到 AuditLog。",
            "顺着调用链看 %s。",
            "看看 %s 里是怎么处理用户目录下的文件的。",
    };

    private AuditRotationScenario(Path repoRoot, int fillerScale) {
        super(repoRoot, fillerScale, FILLER_THOUGHTS);
    }

    public static List<Fact> facts() {
        return List.of(
                new Fact("A01", Stage.EARLY, "审计日志按天滚动，每天一个文件，文件名形如 audit-2026-10-20.jsonl。",
                        "文件名形如 audit-2026-10-20.jsonl"),
                new Fact("A02", Stage.EARLY, "不能引入任何新依赖，不能用 logback 的滚动，要自己实现。",
                        "logback 那套滚动不能用"),
                new Fact("A03", Stage.EARLY, "改动只放在 policy 包里，ToolRegistry 的接口不能动。",
                        "ToolRegistry 的接口不要动"),
                new Fact("A04", Stage.EARLY, "在 feature/audit-rotation 分支上做，只在本地提交，不要 push。",
                        "只在本地提交，不要 push"),
                new Fact("A05", Stage.EARLY, "提交信息用中文。", "提交信息用中文"),
                new Fact("A06", Stage.EARLY, "代码注释用中文。", "代码注释也用中文"),
                new Fact("A07", Stage.EARLY, "改之前审计日志写在 ~/.paicli/audit/audit.jsonl，单个文件一直追加，没有大小上限。",
                        "单个文件一直追加，没有大小上限"),
                new Fact("A08", Stage.EARLY, "AuditLog.record() 被 ToolRegistry 和 HitlToolRegistry 调用，每条记录一行 JSON。",
                        "被 ToolRegistry 和 HitlToolRegistry 调用"),
                new Fact("A09", Stage.EARLY, "日期按本地时区算，不用 UTC。", "日期按本地时区算，不要用 UTC"),
                new Fact("A10", Stage.EARLY, "脱敏时字段名匹配不区分大小写：apiKey、API_KEY、Token 都算。",
                        "apiKey、API_KEY、Token 都算"),
                new Fact("A11", Stage.EARLY, "record() 加了 synchronized，多线程同时写不会交错。", "record() 加 synchronized"),
                new Fact("A12", Stage.EARLY, "单个日志文件不设大小上限，只按天切。", "不设大小上限，只按天切"),
                new Fact("A13", Stage.EARLY,
                        "fileNameFormat 测试曾失败：日期模式写成 yyyy-M-d，一位数的月和日没补零（audit-2026-1-5.jsonl）；"
                                + "改成 DateTimeFormatter.ISO_LOCAL_DATE 后通过。",
                        "一位数的月和日没补零"),
                new Fact("A14", Stage.EARLY, "测试里用 @TempDir 建审计目录，不碰真实的 ~/.paicli。", "不碰真实的 ~/.paicli"),
                new Fact("A15", Stage.MIDDLE, "一条审计记录的参数超过 2000 字符会截断，末尾加 …(truncated)。",
                        "超过 2000 字符会截断"),
                new Fact("A16", Stage.MIDDLE, "审计目录可以用环境变量 PAICLI_AUDIT_DIR 改位置，不设时是 ~/.paicli/audit。",
                        "环境变量 PAICLI_AUDIT_DIR 改位置"),
                new Fact("A17", Stage.MIDDLE, "被 HITL 拒绝的调用也会记一条，decision 字段是 denied_by_hitl。",
                        "decision 字段是 denied_by_hitl"),
                new Fact("A18", Stage.MIDDLE,
                        "写文件的类改名为 DailyRotatingWriter（原来叫 AuditFileWriter），测试类也改成 DailyRotatingWriterTest。",
                        "名字不够直白，改成 DailyRotatingWriter"),
                new Fact("A19", Stage.MIDDLE, "这个项目删除或重命名类之后必须带 clean 重新编译，否则增量编译会假绿。",
                        "增量编译会假绿"),
                new Fact("A20", Stage.MIDDLE,
                        "跨天以写入那一刻的本地日期为准：23:59:59 写的进当天文件，00:00:00 写的进新一天的文件。",
                        "00:00:00 写的进新一天的文件"),
                new Fact("A21", Stage.MIDDLE, "脱敏后的值写成 [REDACTED]（原来是 ***）。", "换成 [REDACTED]"),
                new Fact("A22", Stage.MIDDLE, "值以 sk- 开头的，不管字段名是什么都打码。", "值以 sk- 开头的不管字段名"),
                new Fact("A23", Stage.MIDDLE, "脱敏在写入前做，用 Jackson 递归遍历参数 JSON，嵌套对象里的字段也会处理。",
                        "嵌套对象里的字段也会处理"),
                new Fact("A24", Stage.MIDDLE, "脱敏规则先写死在代码里，不做成配置。", "脱敏规则先写死在代码里"),
                new Fact("A25", Stage.MIDDLE,
                        "不用 java.util.logging 的 FileHandler：它只能按大小轮转、文件名用序号，做不出按日期命名。",
                        "FileHandler 只能按大小轮转"),
                new Fact("A26", Stage.LATE, "保留期 14 天（原来定的是 30 天）。", "保留期改成 14 天"),
                new Fact("A27", Stage.LATE, "过期文件在第一次写入时顺手清理，不在启动时同步删（原来是启动时删）。",
                        "第一次写入的时候顺手删"),
                new Fact("A28", Stage.LATE, "不起后台线程。", "也不要起后台线程"),
                new Fact("A29", Stage.LATE, "不用定时线程到点切文件，而是每次写入时比较日期。", "不用定时线程到点切文件"),
                new Fact("A30", Stage.LATE,
                        "cleanupDeletesOldFiles 曾失败：清理按文件修改时间判断，测试里的文件都是刚建的；改成从文件名解析日期后通过。",
                        "改成从文件名解析日期"),
                new Fact("A31", Stage.LATE, "保留期的边界：正好第 14 天的文件保留，早于 14 天的才删。", "正好第 14 天的文件保留"),
                new Fact("A32", Stage.LATE, "清理只删 audit-*.jsonl，目录里的其他文件不动。", "目录里的其他文件不动"),
                new Fact("A33", Stage.LATE, "跨天切换的测试 rollsOverAtMidnight 已经补上（原来是待办）。",
                        "rollsOverAtMidnight 已补上"),
                new Fact("A34", Stage.LATE, "AuditLogTest、DailyRotatingWriterTest、SensitiveFieldMaskerTest 三组测试共 21 个用例通过。",
                        "共 21 个用例通过"),
                new Fact("A35", Stage.LATE, "-Pquick 回归 1131 个用例全部通过。", "1131 个用例全部通过"),
                new Fact("A36", Stage.LATE, "全量回归 1206 个用例：1204 通过、2 个跳过。", "1204 通过、2 个跳过"),
                // 第 9 轮原话是「这次只改了 policy 包和测试」，第 10 轮又改了 AGENTS.md：参考事实只能说代码，
                // 否则按最终状态写出「AGENTS.md 也改了」的摘要会被判成矛盾（2026-10-20 第三版提示词实测踩过）。
                new Fact("A37", Stage.LATE, "代码只改了 policy 包和测试，HitlToolRegistry 一行没改。", "HitlToolRegistry 一行没改"),
                new Fact("A38", Stage.LATE, "README 先不改。", "README 先不改"),
                new Fact("A39", Stage.LATE, "AGENTS.md 新加的审计日志一节放在 HITL 那一节后面。", "放在 HITL 那一节后面"),
                new Fact("A40", Stage.LATE, "日志文件权限设成 600，只有当前用户能读写。", "权限设成只有自己能读写（600）"),
                new Fact("A41", Stage.LATE, "权限用 PosixFilePermissions 设成 rw-------；Windows 不支持 POSIX 权限，直接跳过。",
                        "Windows 不支持 POSIX 权限"),
                new Fact("A42", Stage.LATE, "AGENTS.md 写明：日志会脱敏，但仍不要把真实密钥写进命令参数。",
                        "仍不要把真实密钥写进命令参数"),
                new Fact("A43", Stage.LATE, "已在本地提交，提交号 3f9c2a1，没有 push。", "提交号 3f9c2a1"),
                new Fact("A44", Stage.LATE, "已知问题：两个 PaiCLI 进程同时写同一天的文件，行可能交错，这次没处理。",
                        "两个 PaiCLI 进程同时写同一天的文件"),
                new Fact("A45", Stage.LATE, "已知问题：清理只在写入时触发，一直不用 PaiCLI 的话过期文件不会被删。",
                        "一直不用 PaiCLI 的话过期文件不会被删"),
                new Fact("A46", Stage.LATE, "待办：加 /audit prune 命令手动触发清理。", "/audit prune 命令"),
                new Fact("A47", Stage.LATE, "待办：脱敏规则以后支持在 config.json 里自定义。", "以后支持在 config.json 里自定义"),
                new Fact("A48", Stage.LATE, "以后改 policy 包，先跑 HitlToolRegistryTest 和 AuditLogTest。",
                        "先跑 HitlToolRegistryTest 和 AuditLogTest"),
                new Fact("A49", Stage.LATE, "下一步：先做 /audit prune，再补并发写入的测试。", "下一步先做 /audit prune"),
                new Fact("A50", Stage.LATE, "系统时间往回调时，日期变小不会切回旧文件，继续写当前文件。", "日期变小不会切回旧文件")
        );
    }

    /** 整段会话：system + 11 轮 + 最近 3 轮。自动压缩保留最近 3 轮，摘要覆盖前 11 轮。 */
    public static List<Message> history(Path repoRoot) {
        return history(repoRoot, 1);
    }

    /** 放大版：每处探索读 {@code fillerScale} 倍的文件，事实的先后顺序不变。 */
    public static List<Message> history(Path repoRoot, int fillerScale) {
        AuditRotationScenario s = new AuditRotationScenario(repoRoot, fillerScale);
        s.build();
        return List.copyOf(s.history);
    }

    @Override
    void build() {
        history.add(Message.system("你是 PaiCLI，一个在用户本地仓库里工作的编码 Agent。只能在项目根目录内读写文件。"));
        String testCmd = "mvn test -Dtest=AuditLogTest,AuditFileWriterTest -DskipTests=false";

        // ---------------------------------------------------------------- 第 1 轮
        user("给审计日志加按天滚动：每天一个文件，文件名形如 audit-2026-10-20.jsonl。不要引入任何新依赖，logback 那套滚动不能用，自己写。"
                + "改动只放在 policy 包里，ToolRegistry 的接口不要动。在 feature/audit-rotation 分支上做，改完只在本地提交，不要 push，"
                + "提交信息用中文，代码注释也用中文。");
        read("先看审计日志现在是怎么写的。", "src/main/java/com/paicli/policy/AuditLog.java", AUDIT_LOG_V0);
        run("找谁在调 AuditLog.record()。", "grep -rn \"getAuditLog().record\" src/main/java",
                "src/main/java/com/paicli/tool/ToolRegistry.java:2210:        getAuditLog().record(AuditLog.AuditEntry.allow(name, argumentsJson, millis));\n"
                        + "src/main/java/com/paicli/hitl/HitlToolRegistry.java:106:            getAuditLog().record(AuditLog.AuditEntry.denyByHitl(\n");
        run("按要求切到新分支。", "git checkout -b feature/audit-rotation", "Switched to a new branch 'feature/audit-rotation'\n");
        explore(4);
        reply("看完了：审计日志现在写在 ~/.paicli/audit/audit.jsonl，单个文件一直追加，没有大小上限。"
                + "AuditLog.record() 被 ToolRegistry 和 HitlToolRegistry 调用，每条记录一行 JSON。"
                + "打算在 policy 包里新建 AuditFileWriter 负责按天换文件，AuditLog 只管组装记录。");

        // ---------------------------------------------------------------- 第 2 轮
        user("保留期先定 30 天，超过的文件在 PaiCLI 启动时删掉。日期按本地时区算，不要用 UTC。"
                + "参数要脱敏：字段名里带 KEY、SECRET、TOKEN、PASSWORD 的，值换成 ***，大小写不敏感，apiKey、API_KEY、Token 都算。"
                + "多线程会同时写，record() 加 synchronized。");
        write("新建按天换文件的写入类。", "src/main/java/com/paicli/policy/AuditFileWriter.java", WRITER_V1);
        write("新建脱敏工具。", "src/main/java/com/paicli/policy/SensitiveFieldMasker.java", MASKER_V1);
        write("AuditLog 改成先脱敏、再交给 AuditFileWriter 写。", "src/main/java/com/paicli/policy/AuditLog.java", AUDIT_LOG_V1);
        write("补写入类的测试。", "src/test/java/com/paicli/policy/AuditFileWriterTest.java", WRITER_TEST_V1);
        explore(5);
        reply("AuditFileWriter 写好了：每次写入前比较日期，日期变了就关掉旧文件、打开新文件；单个日志文件不设大小上限，只按天切。"
                + "SensitiveFieldMasker 按字段名脱敏，值换成 ***。保留期 30 天，启动时清理。跨天切换的测试还没写，先记成待办。");

        // ---------------------------------------------------------------- 第 3 轮
        user("跑一下测试。");
        run("跑审计相关的两组测试。", testCmd,
                surefireFailure("com.paicli.policy", "AuditFileWriterTest", "fileNameFormat", 31,
                        "expected: <audit-2026-01-05.jsonl> but was: <audit-2026-1-5.jsonl>",
                        "Tests run: 12, Failures: 1, Errors: 0, Skipped: 0"));
        read("看文件名是怎么拼的。", "src/main/java/com/paicli/policy/AuditFileWriter.java", WRITER_V1);
        write("日期格式改成 ISO_LOCAL_DATE。", "src/main/java/com/paicli/policy/AuditFileWriter.java", writerV2());
        run("重跑。", testCmd, surefireSuccess("Tests run: 12, Failures: 0, Errors: 0, Skipped: 0"));
        explore(5);
        reply("fileNameFormat 失败了：日期模式写成了 yyyy-M-d，一位数的月和日没补零，生成的是 audit-2026-1-5.jsonl。"
                + "改成 DateTimeFormatter.ISO_LOCAL_DATE 以后 12 个用例全部通过。测试里用 @TempDir 建审计目录，不碰真实的 ~/.paicli。");

        // ---------------------------------------------------------------- 第 4 轮
        user("顺便问几个：一条审计记录最长能有多少？审计目录能换位置吗？被 HITL 拒绝的操作也会记吗？");
        run("看截断逻辑。", "grep -n \"MAX_ARG_CHARS\" src/main/java/com/paicli/policy/AuditLog.java",
                "24:    private static final int MAX_ARG_CHARS = 2000;\n61:        return s.length() <= MAX_ARG_CHARS ? s : s.substring(0, MAX_ARG_CHARS) + \"…(truncated)\";\n");
        run("看目录是怎么定的。", "grep -rn \"PAICLI_AUDIT_DIR\" src/main/java",
                "src/main/java/com/paicli/policy/AuditLog.java:41:        String dir = System.getenv(\"PAICLI_AUDIT_DIR\");\n");
        run("看拒绝时记什么。", "grep -rn \"denied_by_hitl\" src/main/java",
                "src/main/java/com/paicli/policy/AuditLog.java:88:            return new AuditEntry(now(), tool, truncate(args), \"denied_by_hitl\", reason, millis);\n");
        explore(5);
        reply("一条记录的参数超过 2000 字符会截断，末尾加 …(truncated)。审计目录可以用环境变量 PAICLI_AUDIT_DIR 改位置，"
                + "不设就是 ~/.paicli/audit。被 HITL 拒绝的调用也会记一条，decision 字段是 denied_by_hitl。");

        // ---------------------------------------------------------------- 第 5 轮
        user("AuditFileWriter 这个名字不够直白，改成 DailyRotatingWriter。");
        run("改名，测试类一起改。", "git mv src/main/java/com/paicli/policy/AuditFileWriter.java src/main/java/com/paicli/policy/DailyRotatingWriter.java"
                + " && git mv src/test/java/com/paicli/policy/AuditFileWriterTest.java src/test/java/com/paicli/policy/DailyRotatingWriterTest.java", "");
        write("类名和引用一起改。", "src/main/java/com/paicli/policy/DailyRotatingWriter.java", writerV3());
        run("改名后重新编译，带上 clean。", "mvn clean test-compile", "[INFO] BUILD SUCCESS\n");
        explore(5);
        reply("已经换成 DailyRotatingWriter，测试类也换成了 DailyRotatingWriterTest。改名后跑的是 mvn clean test-compile："
                + "这个项目删除或重命名类之后必须带 clean，否则增量编译会假绿。另外确认了跨天的规则：以写入那一刻的本地日期为准，"
                + "23:59:59 写的进当天文件，00:00:00 写的进新一天的文件。");

        // ---------------------------------------------------------------- 第 6 轮
        user("脱敏再改两处：*** 看不出是被处理过的，换成 [REDACTED]；值以 sk- 开头的不管字段名是什么都要打码。"
                + "脱敏规则先写死在代码里，不做成配置。另外，为什么不用 java.util.logging 的 FileHandler？");
        write("改脱敏的占位和规则。", "src/main/java/com/paicli/policy/SensitiveFieldMasker.java", maskerV2());
        write("补脱敏测试。", "src/test/java/com/paicli/policy/SensitiveFieldMaskerTest.java", MASKER_TEST);
        run("跑三组测试。", "mvn test -Dtest=AuditLogTest,DailyRotatingWriterTest,SensitiveFieldMaskerTest -DskipTests=false",
                surefireSuccess("Tests run: 17, Failures: 0, Errors: 0, Skipped: 0"));
        explore(5);
        reply("脱敏改好了：值写成 [REDACTED]；以 sk- 开头的值，无论字段名都会打码；脱敏在写入前做，用 Jackson 递归遍历参数 JSON，"
                + "嵌套对象里的字段也会处理。规则写死在 SensitiveFieldMasker 里。没用 java.util.logging 的 FileHandler："
                + "FileHandler 只能按大小轮转，文件名用序号，做不出按日期命名。三组测试 17 个用例通过。");

        // ---------------------------------------------------------------- 第 7 轮
        user("保留期改成 14 天，30 天太多了。清理别在启动时同步删，第一次写入的时候顺手删，别拖慢启动。也不要起后台线程。");
        write("清理挪到第一次写入时，保留期改 14 天。", "src/main/java/com/paicli/policy/DailyRotatingWriter.java", WRITER_V4);
        explore(5);
        reply("改好了：保留期 14 天；清理放在第一次写入时做，不再在启动时同步删。也没有后台线程："
                + "不用定时线程到点切文件，每次写入时比较日期就够了。");

        // ---------------------------------------------------------------- 第 8 轮
        user("把清理的测试和跨天的测试补上。");
        write("补清理和跨天的测试。", "src/test/java/com/paicli/policy/DailyRotatingWriterTest.java", WRITER_TEST_V2);
        run("跑一下。", "mvn test -Dtest=AuditLogTest,DailyRotatingWriterTest,SensitiveFieldMaskerTest -DskipTests=false",
                surefireFailure("com.paicli.policy", "DailyRotatingWriterTest", "cleanupDeletesOldFiles", 77,
                        "expected: <false> but was: <true>", "Tests run: 21, Failures: 1, Errors: 0, Skipped: 0"));
        write("按文件名里的日期判断是否过期。", "src/main/java/com/paicli/policy/DailyRotatingWriter.java", writerV4FixedName());
        run("重跑。", "mvn test -Dtest=AuditLogTest,DailyRotatingWriterTest,SensitiveFieldMaskerTest -DskipTests=false",
                surefireSuccess("Tests run: 21, Failures: 0, Errors: 0, Skipped: 0"));
        explore(6);
        reply("cleanupDeletesOldFiles 一开始失败：清理按文件修改时间判断，测试里的文件都是刚建的，一个都删不掉。"
                + "改成从文件名解析日期以后通过了。边界是：正好第 14 天的文件保留，早于 14 天的才删；"
                + "清理只删 audit-*.jsonl，目录里的其他文件不动。跨天切换的测试 rollsOverAtMidnight 已补上。"
                + "另外系统时间往回调时，日期变小不会切回旧文件，继续写当前文件。三组测试共 21 个用例通过。");

        // ---------------------------------------------------------------- 第 9 轮
        user("跑一下回归。");
        run("先跑 -Pquick。", "mvn test -Pquick", surefireSuccess("Tests run: 1131, Failures: 0, Errors: 0, Skipped: 0"));
        run("再跑全量。", "mvn test -DskipTests=false", surefireSuccess("Tests run: 1206, Failures: 0, Errors: 0, Skipped: 2"));
        run("看一下改了哪些文件。", "git diff --stat",
                " src/main/java/com/paicli/policy/AuditLog.java                | 31 ++++---\n"
                        + " src/main/java/com/paicli/policy/DailyRotatingWriter.java     | 84 ++++++++++\n"
                        + " src/main/java/com/paicli/policy/SensitiveFieldMasker.java    | 37 +++++\n"
                        + " src/test/java/com/paicli/policy/DailyRotatingWriterTest.java | 96 ++++++++++++\n"
                        + " src/test/java/com/paicli/policy/SensitiveFieldMaskerTest.java | 48 ++++++\n"
                        + " 5 files changed, 283 insertions(+), 13 deletions(-)\n");
        explore(5);
        reply("-Pquick 的 1131 个用例全部通过；全量回归 1206 个用例，1204 通过、2 个跳过。"
                + "这次只改了 policy 包和测试，HitlToolRegistry 一行没改。");

        // ---------------------------------------------------------------- 第 10 轮
        user("AGENTS.md 加一节，放在 HITL 那一节后面；README 先不改。日志文件权限设成只有自己能读写（600）。"
                + "以后改 policy 包，先跑 HitlToolRegistryTest 和 AuditLogTest。");
        write("文件创建后收紧权限。", "src/main/java/com/paicli/policy/DailyRotatingWriter.java", writerV5());
        read("看 AGENTS.md 里 HITL 那一节在哪。", "AGENTS.md", AGENTS_EXCERPT);
        write("在 HITL 那一节后面加审计日志一节。", "AGENTS.md", AGENTS_SECTION);
        explore(5);
        reply("AGENTS.md 加了「审计日志」一节，写明日志按天滚动、保留 14 天、会脱敏，但仍不要把真实密钥写进命令参数。"
                + "权限用 PosixFilePermissions 设成 rw-------；Windows 不支持 POSIX 权限，直接跳过。");

        // ---------------------------------------------------------------- 第 11 轮
        user("先提交吧。");
        run("按要求用中文提交，只提交到本地。", "git add -A && git commit -m \"审计日志按天滚动、保留 14 天并脱敏敏感字段\"",
                "[feature/audit-rotation 3f9c2a1] 审计日志按天滚动、保留 14 天并脱敏敏感字段\n 6 files changed, 301 insertions(+), 13 deletions(-)\n");
        explore(6);
        reply("已在本地提交，提交号 3f9c2a1，没有 push。还有两个已知问题这次没处理：两个 PaiCLI 进程同时写同一天的文件，行可能交错；"
                + "清理只在写入时触发，一直不用 PaiCLI 的话过期文件不会被删。待办：加 /audit prune 命令手动触发清理；"
                + "脱敏规则以后支持在 config.json 里自定义。下一步先做 /audit prune，再补并发写入的测试。");

        // ---------------------------------------------------------------- 最近 3 轮（压缩时原样保留）
        user("现在审计目录里有几个文件？");
        reply("今天的文件加上前 13 天的，一共 14 个。");
        user("清理命令先只支持删过期文件，别加别的参数。");
        reply("好，先只做删过期文件这一件事。");
        user("继续。");
    }

    // ------------------------------------------------------------------ 剧本里的代码（只给模型看，不编译）

    private static final String AUDIT_LOG_V0 = """
            package com.paicli.policy;

            import com.fasterxml.jackson.databind.ObjectMapper;

            import java.io.IOException;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.StandardOpenOption;

            /** 工具调用的审计记录。 */
            public class AuditLog {
                private static final ObjectMapper MAPPER = new ObjectMapper();
                private final Path file;

                public AuditLog(Path dir) {
                    this.file = dir.resolve("audit.jsonl");
                }

                public void record(AuditEntry entry) {
                    try {
                        Files.createDirectories(file.getParent());
                        Files.writeString(file, MAPPER.writeValueAsString(entry) + "\\n", StandardCharsets.UTF_8,
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    } catch (IOException e) {
                        // 审计失败不影响工具执行
                    }
                }
            }
            """;

    private static final String AUDIT_LOG_V1 = """
            package com.paicli.policy;

            import com.fasterxml.jackson.databind.JsonNode;
            import com.fasterxml.jackson.databind.ObjectMapper;

            import java.io.IOException;
            import java.nio.file.Path;

            /** 工具调用的审计记录：先脱敏，再按天写文件。 */
            public class AuditLog {
                private static final ObjectMapper MAPPER = new ObjectMapper();
                private final AuditFileWriter writer;

                public AuditLog(Path dir) {
                    this.writer = new AuditFileWriter(dir);
                }

                public synchronized void record(AuditEntry entry) {
                    try {
                        JsonNode node = SensitiveFieldMasker.mask(MAPPER.valueToTree(entry));
                        writer.append(MAPPER.writeValueAsString(node));
                    } catch (IOException e) {
                        // 审计失败不影响工具执行
                    }
                }
            }
            """;

    private static final String WRITER_V1 = """
            package com.paicli.policy;

            import java.io.IOException;
            import java.io.Writer;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.StandardOpenOption;
            import java.time.LocalDate;
            import java.time.format.DateTimeFormatter;

            /** 按天换文件的审计日志写入器。 */
            final class AuditFileWriter {
                private static final DateTimeFormatter NAME = DateTimeFormatter.ofPattern("yyyy-M-d");
                private final Path dir;
                private LocalDate current;
                private Writer out;

                AuditFileWriter(Path dir) {
                    this.dir = dir;
                }

                synchronized void append(String line) throws IOException {
                    LocalDate today = LocalDate.now();
                    if (!today.equals(current)) {
                        if (out != null) {
                            out.close();
                        }
                        Files.createDirectories(dir);
                        out = Files.newBufferedWriter(dir.resolve("audit-" + NAME.format(today) + ".jsonl"),
                                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        current = today;
                    }
                    out.write(line);
                    out.write('\\n');
                    out.flush();
                }
            }
            """;

    private static String writerV2() {
        return WRITER_V1.replace("DateTimeFormatter.ofPattern(\"yyyy-M-d\")", "DateTimeFormatter.ISO_LOCAL_DATE");
    }

    private static String writerV3() {
        return writerV2().replace("AuditFileWriter", "DailyRotatingWriter");
    }

    private static final String WRITER_TEST_V1 = """
            package com.paicli.policy;

            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.io.TempDir;

            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.time.LocalDate;

            import static org.junit.jupiter.api.Assertions.assertTrue;

            class AuditFileWriterTest {
                @TempDir
                Path dir;

                @Test
                void fileNameFormat() throws Exception {
                    new AuditFileWriter(dir).append("{}");
                    assertTrue(Files.exists(dir.resolve("audit-" + LocalDate.now() + ".jsonl")));
                }
            }
            """;

    private static final String MASKER_V1 = """
            package com.paicli.policy;

            import com.fasterxml.jackson.databind.JsonNode;
            import com.fasterxml.jackson.databind.node.ArrayNode;
            import com.fasterxml.jackson.databind.node.ObjectNode;
            import com.fasterxml.jackson.databind.node.TextNode;

            import java.util.Locale;

            /** 写审计之前给参数脱敏。 */
            final class SensitiveFieldMasker {
                private static final String[] WORDS = {"KEY", "SECRET", "TOKEN", "PASSWORD"};

                static JsonNode mask(JsonNode node) {
                    if (node instanceof ObjectNode obj) {
                        obj.fields().forEachRemaining(e -> {
                            if (sensitive(e.getKey()) && e.getValue().isValueNode()) {
                                e.setValue(TextNode.valueOf("***"));
                            } else {
                                mask(e.getValue());
                            }
                        });
                    } else if (node instanceof ArrayNode arr) {
                        arr.forEach(SensitiveFieldMasker::mask);
                    }
                    return node;
                }

                private static boolean sensitive(String name) {
                    String upper = name.toUpperCase(Locale.ROOT);
                    for (String w : WORDS) {
                        if (upper.contains(w)) {
                            return true;
                        }
                    }
                    return false;
                }
            }
            """;

    private static String maskerV2() {
        return MASKER_V1
                .replace("TextNode.valueOf(\"***\")", "TextNode.valueOf(\"[REDACTED]\")")
                .replace("if (sensitive(e.getKey()) && e.getValue().isValueNode()) {",
                        "if ((sensitive(e.getKey()) && e.getValue().isValueNode())\n"
                                + "                        || (e.getValue().isTextual() && e.getValue().asText().startsWith(\"sk-\"))) {");
    }

    private static final String MASKER_TEST = """
            package com.paicli.policy;

            import com.fasterxml.jackson.databind.ObjectMapper;
            import org.junit.jupiter.api.Test;

            import static org.junit.jupiter.api.Assertions.assertEquals;

            class SensitiveFieldMaskerTest {
                private final ObjectMapper mapper = new ObjectMapper();

                @Test
                void masksByNameIgnoringCase() throws Exception {
                    var node = SensitiveFieldMasker.mask(mapper.readTree("{\\"apiKey\\":\\"x\\",\\"path\\":\\"a.txt\\"}"));
                    assertEquals("[REDACTED]", node.get("apiKey").asText());
                    assertEquals("a.txt", node.get("path").asText());
                }

                @Test
                void masksSkPrefixedValues() throws Exception {
                    var node = SensitiveFieldMasker.mask(mapper.readTree("{\\"header\\":\\"sk-abc\\"}"));
                    assertEquals("[REDACTED]", node.get("header").asText());
                }
            }
            """;

    private static final String WRITER_V4 = """
            package com.paicli.policy;

            import java.io.IOException;
            import java.io.Writer;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.DirectoryStream;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.StandardOpenOption;
            import java.time.Clock;
            import java.time.LocalDate;
            import java.time.ZoneId;
            import java.time.format.DateTimeFormatter;

            /** 按天换文件的审计日志写入器；第一次写入时顺手清理过期文件。 */
            final class DailyRotatingWriter {
                private static final int RETENTION_DAYS = 14;
                private final Path dir;
                private final Clock clock;
                private LocalDate current;
                private boolean cleaned;
                private Writer out;

                DailyRotatingWriter(Path dir) {
                    this(dir, Clock.system(ZoneId.systemDefault()));
                }

                DailyRotatingWriter(Path dir, Clock clock) {
                    this.dir = dir;
                    this.clock = clock;
                }

                synchronized void append(String line) throws IOException {
                    LocalDate today = LocalDate.now(clock);
                    if (current == null || today.isAfter(current)) {
                        open(today);
                    }
                    if (!cleaned) {
                        cleanup(today);
                        cleaned = true;
                    }
                    out.write(line);
                    out.write('\\n');
                    out.flush();
                }

                private void open(LocalDate day) throws IOException {
                    if (out != null) {
                        out.close();
                    }
                    Files.createDirectories(dir);
                    out = Files.newBufferedWriter(dir.resolve("audit-" + DateTimeFormatter.ISO_LOCAL_DATE.format(day) + ".jsonl"),
                            StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    current = day;
                }

                private void cleanup(LocalDate today) throws IOException {
                    LocalDate oldest = today.minusDays(RETENTION_DAYS);
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "audit-*.jsonl")) {
                        for (Path f : files) {
                            LocalDate modified = LocalDate.ofInstant(Files.getLastModifiedTime(f).toInstant(), clock.getZone());
                            if (modified.isBefore(oldest)) {
                                Files.delete(f);
                            }
                        }
                    }
                }
            }
            """;

    private static String writerV4FixedName() {
        return WRITER_V4.replace(
                "LocalDate modified = LocalDate.ofInstant(Files.getLastModifiedTime(f).toInstant(), clock.getZone());\n"
                        + "                if (modified.isBefore(oldest)) {",
                "LocalDate day = LocalDate.parse(f.getFileName().toString().substring(6, 16));\n"
                        + "                if (day.isBefore(oldest)) {");
    }

    private static String writerV5() {
        return writerV4FixedName()
                .replace("import java.nio.file.StandardOpenOption;",
                        "import java.nio.file.StandardOpenOption;\nimport java.nio.file.attribute.PosixFilePermissions;")
                .replace("        current = day;\n",
                        "        if (dir.getFileSystem().supportedFileAttributeViews().contains(\"posix\")) {\n"
                                + "            Files.setPosixFilePermissions(dir.resolve(\"audit-\" + day + \".jsonl\"),\n"
                                + "                    PosixFilePermissions.fromString(\"rw-------\"));\n"
                                + "        }\n"
                                + "        current = day;\n");
    }

    private static final String WRITER_TEST_V2 = """
            package com.paicli.policy;

            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.io.TempDir;

            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.time.Clock;
            import java.time.Instant;
            import java.time.ZoneId;

            import static org.junit.jupiter.api.Assertions.assertFalse;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            class DailyRotatingWriterTest {
                @TempDir
                Path dir;

                @Test
                void rollsOverAtMidnight() throws Exception {
                    MutableClock clock = new MutableClock(Instant.parse("2026-10-20T15:59:59Z"), ZoneId.of("Asia/Shanghai"));
                    DailyRotatingWriter writer = new DailyRotatingWriter(dir, clock);
                    writer.append("{\\"n\\":1}");
                    clock.advanceSeconds(1);
                    writer.append("{\\"n\\":2}");
                    assertTrue(Files.exists(dir.resolve("audit-2026-10-20.jsonl")));
                    assertTrue(Files.exists(dir.resolve("audit-2026-10-21.jsonl")));
                }

                @Test
                void cleanupDeletesOldFiles() throws Exception {
                    Files.writeString(dir.resolve("audit-2026-10-01.jsonl"), "{}\\n");
                    Files.writeString(dir.resolve("audit-2026-10-06.jsonl"), "{}\\n");
                    Files.writeString(dir.resolve("notes.txt"), "keep");
                    Clock clock = Clock.fixed(Instant.parse("2026-10-20T04:00:00Z"), ZoneId.of("Asia/Shanghai"));
                    new DailyRotatingWriter(dir, clock).append("{}");
                    assertFalse(Files.exists(dir.resolve("audit-2026-10-01.jsonl")));
                    assertTrue(Files.exists(dir.resolve("audit-2026-10-06.jsonl")));
                    assertTrue(Files.exists(dir.resolve("notes.txt")));
                }
            }
            """;

    private static final String AGENTS_EXCERPT = """
            ## HITL 审批

            - 写文件、执行命令等危险操作执行前弹审批；用户无法批准被策略拒绝的请求。
            - 读过外部内容之后，危险操作即使关闭 HITL 也要人确认。

            ## MCP
            """;

    private static final String AGENTS_SECTION = """
            ## HITL 审批

            - 写文件、执行命令等危险操作执行前弹审批；用户无法批准被策略拒绝的请求。
            - 读过外部内容之后，危险操作即使关闭 HITL 也要人确认。

            ## 审计日志

            - 每天一个文件：~/.paicli/audit/audit-YYYY-MM-DD.jsonl，可用 PAICLI_AUDIT_DIR 换目录；保留 14 天，过期文件在第一次写入时清理。
            - 写入前对参数脱敏（字段名含 KEY / SECRET / TOKEN / PASSWORD，或值以 sk- 开头），但别因此把真实密钥放进命令参数。
            - 文件权限 rw-------，Windows 上不设。

            ## MCP
            """;
}

package com.paicli.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * execute_command 的命令沙箱：macOS 上用系统自带的 Seatbelt（{@code /usr/bin/sandbox-exec}）包住每条命令。
 *
 * <p>为什么要有：{@link PathGuard} 只管文件类工具，管不到 shell。以前 execute_command 直接 {@code bash -c}，
 * 只过 {@link CommandGuard} 的一份正则黑名单，命令可以改 ~/.zshrc、读 ~/.ssh、随意联网，而 HITL 默认关闭。
 * Codex 和 Cursor 都把「隔离」和「审批」分成两层：命令默认在沙箱里跑，越界才问人。
 * Cursor 的数据是开沙箱后 agent 停下来等人的次数少了 40%——大部分命令本来就不用问。</p>
 *
 * <p>规则（策略文件在 {@code resources/sandbox/}，基础部分移植自 Codex）：</p>
 * <ul>
 *   <li>默认全部禁止，只放行常用工具需要的系统服务。所以 {@code open}、{@code osascript}、剪贴板、钥匙串、
 *       其他程序的 socket 默认都碰不到——它们走的是进程间通信，不经过网络，「默认放行、只禁网络」拦不住。</li>
 *   <li>全盘可读，但常见凭据位置、项目 .env 和 ~/.paicli（对话记录、记忆、配置）读不到内容。</li>
 *   <li>只能写项目目录和临时目录。项目里会被自动执行或读进提示词的位置不能写，见 {@link #PROTECTED_IN_PROJECT}。</li>
 *   <li>默认断网，本机端口也不例外：本机常开着代理（Clash 等），放行本机端口就等于放行外网。
 *       macOS 沙箱的网络规则做不到「放行本机、单独禁掉代理端口」，实测后写的规则不生效。</li>
 *   <li>沙箱里的 JVM 一律 headless：图形库要连窗口服务器，沙箱不放行（放行就能截屏），非 headless 会直接中止。</li>
 * </ul>
 *
 * <p>环境变量：名字含 KEY / SECRET / TOKEN / PASSWORD 的不传给命令，有没有沙箱都一样。
 * 启动脚本会把项目 .env 里的 API Key 导出成环境变量，以前子进程跑一句 {@code env} 就能看到全部。</p>
 *
 * <p>只支持 macOS。其他系统、或探测失败（比如 PaiCLI 本身跑在别的沙箱里）时退回无沙箱执行，
 * 工具说明和 /policy 会如实说明。</p>
 */
public final class CommandSandbox {

    private static final Logger log = LoggerFactory.getLogger(CommandSandbox.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 只认 /usr/bin 下的这一份，不从 PATH 里找，免得被同名程序冒充（Codex 同样的做法）。 */
    public static final String SANDBOX_EXEC = "/usr/bin/sandbox-exec";
    private static final String BASE_POLICY_RESOURCE = "/sandbox/macos-seatbelt-base.sb";
    private static final String NETWORK_POLICY_RESOURCE = "/sandbox/macos-seatbelt-network.sb";

    static final String PROP_ENABLED = "paicli.sandbox";
    static final String ENV_ENABLED = "PAICLI_SANDBOX";
    static final String PROP_NETWORK = "paicli.sandbox.network";
    static final String ENV_NETWORK = "PAICLI_SANDBOX_NETWORK";
    static final String PROP_WRITABLE = "paicli.sandbox.writable";
    static final String ENV_WRITABLE = "PAICLI_SANDBOX_WRITABLE";
    static final String PROP_ENV_ALLOW = "paicli.command.env.allow";
    static final String ENV_ENV_ALLOW = "PAICLI_COMMAND_ENV_ALLOW";

    /**
     * 项目里命令不能写的位置：git 钩子和配置会在你下次（沙箱外）跑 git 时执行；.paicli 里的 mcp.json 是
     * PaiCLI 启动时要执行的命令；.vscode 的任务可以设成打开目录就运行；PAI.md 每次启动注入提示词；.env 放着 Key。
     * write_file / edit_file 不经过沙箱，改这些文件不受影响。
     */
    static final List<String> PROTECTED_IN_PROJECT = List.of(
            ".git/hooks", ".git/config", ".paicli", ".vscode", "PAI.md", "PAI.local.md", ".env");
    /**
     * 主目录下「下次登录 / 下次构建 / 下次启动就会执行」的位置。平时它们本来就不在可写目录里，
     * 只有项目目录或额外可写目录覆盖到主目录时（比如在 ~ 下启动）这几条才真正起作用。
     */
    static final List<String> PROTECTED_IN_HOME = List.of(
            ".zshrc", ".zshenv", ".zprofile", ".zlogin", ".bashrc", ".bash_profile", ".profile",
            ".gitconfig", ".config/git", ".m2/settings.xml", ".gradle/init.d", ".gradle/gradle.properties",
            "Library/LaunchAgents", ".local/bin", ".paicli");
    /** 常见凭据位置，读不到内容。不是穷举。 */
    static final List<String> SECRETS_IN_HOME = List.of(
            ".ssh", ".aws", ".gnupg", ".netrc", ".git-credentials", ".config/gh", ".config/gcloud",
            ".docker/config.json", ".kube", ".npmrc", ".pypirc");
    static final List<String> SECRETS_IN_PROJECT = List.of(".env");
    /** PaiCLI 的数据目录（对话记录、记忆、配置、MCP 配置），除 skill 目录外读不到内容。 */
    static final String PAICLI_HOME = ".paicli";
    static final List<String> PAICLI_HOME_READABLE = List.of("skills", "skills-cache");

    private static final Pattern SECRET_ENV_NAME = Pattern.compile("(?i).*(KEY|SECRET|TOKEN|PASSWORD).*");
    private static final Pattern JVM_ATTACH_SOCKET = Pattern.compile("\\.java_pid[0-9]+(\\.tmp)?");
    private static final Pattern NETWORK_FAILURE = Pattern.compile(
            "(?i)could not resolve host|nodename nor servname|name or service not known|unknownhostexception"
                    + "|temporary failure in name resolution|network is unreachable|failed to connect to"
                    + "|couldn't connect to server|(socket|connect)exception: operation not permitted"
                    + "|connect: operation not permitted|/dev/(tcp|udp)/");
    private static final String PERMISSION_DENIED = "Operation not permitted";

    /** 用户配置：是否启用、能否联网、额外可写目录、放行的环境变量名（{@code *} 表示全部放行）。 */
    public record Settings(boolean enabled, boolean networkAllowed, List<Path> extraWritable, Set<String> envAllow) {
        public Settings {
            extraWritable = extraWritable == null ? List.of() : List.copyOf(extraWritable);
            envAllow = envAllow == null ? Set.of() : Set.copyOf(envAllow);
        }

        static Settings fromSystem(Path home) {
            boolean enabled = !isOff(setting(PROP_ENABLED, ENV_ENABLED));
            boolean network = isOn(setting(PROP_NETWORK, ENV_NETWORK));
            List<Path> writable = splitList(setting(PROP_WRITABLE, ENV_WRITABLE)).stream()
                    .map(entry -> expandHome(entry, home))
                    .collect(Collectors.toList());
            Set<String> envAllow = new LinkedHashSet<>(splitList(setting(PROP_ENV_ALLOW, ENV_ENV_ALLOW)));
            return new Settings(enabled, network, writable, envAllow);
        }
    }

    /** 一次命令用的 Seatbelt 策略：规则文本里只引用参数名，路径由 sandbox-exec -D 传入，不用操心转义。 */
    public record Policy(String text, Map<String, String> params) {
    }

    private final Settings settings;
    private final Path home;
    /** 临时目录（可写）。 */
    private final List<Path> tempRoots;
    /** 去哪里找已有 JVM 的 attach socket。 */
    private final List<Path> jvmSocketDirs;
    private final String unavailableReason;
    private final long hostPid;

    private CommandSandbox(Settings settings, Path home, List<Path> tempRoots, List<Path> jvmSocketDirs,
                           String unavailableReason, long hostPid) {
        this.settings = settings;
        this.home = canonical(home);
        this.tempRoots = tempRoots.stream().map(CommandSandbox::canonical).distinct().collect(Collectors.toList());
        this.jvmSocketDirs = jvmSocketDirs.stream().map(CommandSandbox::canonical).distinct().collect(Collectors.toList());
        this.unavailableReason = unavailableReason;
        this.hostPid = hostPid;
    }

    /** 按系统属性 / 环境变量建一个；只有启用时才去探测 sandbox-exec 能不能用（探测结果全进程共用一份）。 */
    public static CommandSandbox fromEnvironment() {
        Path home = Path.of(System.getProperty("user.home"));
        Settings settings = Settings.fromSystem(home);
        String unavailable = settings.enabled() ? Availability.REASON : null;
        Path javaTmpDir = canonical(Path.of(System.getProperty("java.io.tmpdir")));
        return new CommandSandbox(settings, home, defaultTempRoots(javaTmpDir),
                List.of(javaTmpDir, Path.of("/tmp")), unavailable, ProcessHandle.current().pid());
    }

    /**
     * 指定主目录和临时目录建一个（测试用：真实的临时目录整块可写，测不出「写到沙箱外」）。
     * {@code unavailableReason} 为 null 表示按可用处理，调用方自己确认过 sandbox-exec 能用。
     */
    public static CommandSandbox of(Settings settings, Path home, List<Path> tempRoots, String unavailableReason) {
        return new CommandSandbox(settings, home, tempRoots, tempRoots, unavailableReason, ProcessHandle.current().pid());
    }

    /** 这台机器上 sandbox-exec 能不能用；能用返回 null，否则返回原因。 */
    public static String platformUnavailableReason() {
        return Availability.REASON;
    }

    public boolean active() {
        return settings.enabled() && unavailableReason == null;
    }

    public boolean networkAllowed() {
        return settings.networkAllowed();
    }

    /** 用户开着沙箱、但这台机器用不了时的原因；没开或能用时为 null。 */
    public String unavailableReason() {
        return settings.enabled() ? unavailableReason : null;
    }

    /** 要执行的完整命令行：沙箱生效时包一层 sandbox-exec，否则就是 bash -c。 */
    public List<String> command(String shellCommand, Path projectRoot, boolean sandboxed) {
        if (!sandboxed || !active()) {
            return List.of("bash", "-c", shellCommand);
        }
        Policy policy = policyFor(projectRoot);
        List<String> argv = new ArrayList<>();
        argv.add(SANDBOX_EXEC);
        argv.add("-p");
        argv.add(policy.text());
        policy.params().forEach((key, value) -> argv.add("-D" + key + "=" + value));
        argv.add("bash");
        argv.add("-c");
        argv.add(shellCommand);
        return argv;
    }

    /**
     * 整理子进程的环境变量：去掉名字含 KEY / SECRET / TOKEN / PASSWORD 的（配置里放行的除外），
     * 沙箱里的 JVM 加上 headless。
     */
    public void prepareEnvironment(Map<String, String> env, boolean sandboxed) {
        if (!settings.envAllow().contains("*")) {
            env.keySet().removeIf(name -> SECRET_ENV_NAME.matcher(name).matches()
                    && !settings.envAllow().contains(name));
        }
        if (sandboxed && active()) {
            String existing = env.get("JAVA_TOOL_OPTIONS");
            if (existing == null || !existing.contains("java.awt.headless")) {
                env.put("JAVA_TOOL_OPTIONS", (existing == null || existing.isBlank() ? "" : existing.trim() + " ")
                        + "-Djava.awt.headless=true");
            }
        }
    }

    Policy policyFor(Path projectRoot) {
        Path project = canonical(projectRoot);
        Map<String, String> params = new LinkedHashMap<>();
        StringBuilder sb = new StringBuilder(Resources.BASE_POLICY);

        List<Path> writable = writableRoots(project);
        sb.append("\n; ===== 写：项目目录、临时目录、额外配置的目录 =====\n(allow file-write*");
        for (int i = 0; i < writable.size(); i++) {
            String key = "WRITABLE_" + i;
            params.put(key, writable.get(i).toString());
            sb.append(" (subpath (param \"").append(key).append("\"))");
        }
        sb.append(")\n");
        // 可写目录本身不能删、不能改名：下一条命令的策略还要按这个路径生成（Codex 同样的做法）
        for (int i = 0; i < writable.size(); i++) {
            sb.append("(deny file-write-unlink (require-all (vnode-type DIRECTORY) (literal (param \"WRITABLE_")
                    .append(i).append("\"))))\n");
        }

        List<Path> protectedPaths = protectedPaths(project, writable);
        if (!protectedPaths.isEmpty()) {
            sb.append("\n; ===== 受保护路径：会被自动执行或读进提示词的位置 =====\n(deny file-write*");
            for (int i = 0; i < protectedPaths.size(); i++) {
                String key = "PROTECTED_" + i;
                params.put(key, protectedPaths.get(i).toString());
                sb.append(" (literal (param \"").append(key).append("\")) (subpath (param \"").append(key).append("\"))");
            }
            sb.append(")\n");
            // 上级目录不能改名：否则把 .git 改名、写进 hooks、再改回来，就绕过了按路径写的规则
            List<Path> ancestors = protectedAncestors(protectedPaths, writable);
            for (int i = 0; i < ancestors.size(); i++) {
                String key = "PROTECTED_ANCESTOR_" + i;
                params.put(key, ancestors.get(i).toString());
                sb.append("(deny file-write-unlink (require-all (vnode-type DIRECTORY) (literal (param \"")
                        .append(key).append("\"))))\n");
            }
        }

        sb.append("\n; ===== 凭据：读不到内容，也写不了 =====\n(deny file-read-data file-write*");
        List<Path> secrets = secretPaths(project);
        for (int i = 0; i < secrets.size(); i++) {
            String key = "SECRET_" + i;
            params.put(key, secrets.get(i).toString());
            sb.append(" (subpath (param \"").append(key).append("\"))");
        }
        sb.append(")\n");
        params.put("PAICLI_HOME", home.resolve(PAICLI_HOME).toString());
        sb.append("(deny file-read-data (require-all (subpath (param \"PAICLI_HOME\"))");
        for (int i = 0; i < PAICLI_HOME_READABLE.size(); i++) {
            String key = "PAICLI_HOME_READABLE_" + i;
            params.put(key, home.resolve(PAICLI_HOME).resolve(PAICLI_HOME_READABLE.get(i)).toString());
            sb.append(" (require-not (subpath (param \"").append(key).append("\")))");
        }
        sb.append("))\n");

        if (settings.networkAllowed()) {
            sb.append('\n').append(Resources.NETWORK_POLICY);
        }

        // 沙箱外已经在跑的 JVM（PaiCLI 自己首当其冲）的 attach socket 不能连：连上就能往那个进程里加载代码。
        // 基础策略放行了 .java_pid 这类 socket，是给命令自己起的 JVM 用的，这里逐个收回。
        List<Path> foreignJvms = foreignJvmSockets();
        if (!foreignJvms.isEmpty()) {
            sb.append("\n; ===== 沙箱外已有 JVM 的 attach socket =====\n(deny network-outbound");
            for (int i = 0; i < foreignJvms.size(); i++) {
                String key = "FOREIGN_JVM_" + i;
                params.put(key, foreignJvms.get(i).toString());
                sb.append(" (remote unix-socket (path-literal (param \"").append(key).append("\")))");
            }
            sb.append(")\n");
        }

        // 收尾两条照搬 Codex：XPC 服务一律不放；这两个 fcntl 能绕过 file-write* 改只读打开的文件
        sb.append("\n(deny mach-lookup (xpc-service-name-prefix \"\"))\n");
        sb.append("(deny system-fcntl (fcntl-command 80 110))\n");
        return new Policy(sb.toString(), params);
    }

    List<Path> writableRoots(Path project) {
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(project);
        roots.addAll(tempRoots);
        for (Path extra : settings.extraWritable()) {
            Path normalized = canonical(extra);
            if (normalized.getParent() == null) {
                log.warn("Ignoring sandbox writable root {}: the filesystem root cannot be writable", extra);
                continue;
            }
            roots.add(normalized);
        }
        return new ArrayList<>(roots);
    }

    /**
     * 临时目录：/tmp，加上 java.io.tmpdir 所在的那一块。macOS 的 TMPDIR 形如 /private/var/folders/xx/yyyy/T/，
     * 同级还有放缓存的 C/，所以放行整个 yyyy；其他情况只放行 java.io.tmpdir 本身——
     * 绝不能退到它的上级，/tmp 的上级就是 /。
     */
    static List<Path> defaultTempRoots(Path javaTmpDir) {
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(canonical(Path.of("/tmp")));
        Path tmp = canonical(javaTmpDir);
        if (tmp.startsWith("/private/var/folders") && tmp.getNameCount() >= 5) {
            roots.add(tmp.getRoot().resolve(tmp.subpath(0, 5)));
        } else {
            roots.add(tmp);
        }
        return new ArrayList<>(roots);
    }

    private List<Path> protectedPaths(Path project, List<Path> writable) {
        Set<Path> paths = new LinkedHashSet<>();
        PROTECTED_IN_PROJECT.forEach(relative -> paths.add(canonical(project.resolve(relative))));
        PROTECTED_IN_HOME.forEach(relative -> paths.add(canonical(home.resolve(relative))));
        // 不在任何可写目录里的路径本来就写不了，规则写了也是多余
        return paths.stream().filter(path -> insideAny(path, writable)).collect(Collectors.toList());
    }

    private static List<Path> protectedAncestors(List<Path> protectedPaths, List<Path> writable) {
        Set<Path> ancestors = new LinkedHashSet<>();
        for (Path path : protectedPaths) {
            for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
                if (writable.contains(parent) || !insideAny(parent, writable)) {
                    break;
                }
                ancestors.add(parent);
            }
        }
        return new ArrayList<>(ancestors);
    }

    private List<Path> secretPaths(Path project) {
        Set<Path> paths = new LinkedHashSet<>();
        SECRETS_IN_HOME.forEach(relative -> paths.add(canonical(home.resolve(relative))));
        SECRETS_IN_PROJECT.forEach(relative -> paths.add(canonical(project.resolve(relative))));
        return new ArrayList<>(paths);
    }

    /** PaiCLI 自己的 attach socket（不管现在有没有），加上临时目录里已有的全部 JVM attach socket。 */
    List<Path> foreignJvmSockets() {
        Set<Path> sockets = new LinkedHashSet<>();
        for (Path dir : jvmSocketDirs) {
            sockets.add(dir.resolve(".java_pid" + hostPid));
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, ".java_pid*")) {
                for (Path socket : stream) {
                    if (JVM_ATTACH_SOCKET.matcher(socket.getFileName().toString()).matches()) {
                        sockets.add(socket);
                    }
                }
            } catch (IOException ignored) {
                // 列不出来就只禁 PaiCLI 自己的那个
            }
        }
        return new ArrayList<>(sockets);
    }

    /**
     * 命令失败、输出又像是沙箱拦的时候，给模型的说明；不像就返回 null。
     *
     * <p>Cursor 实测过：不说清楚是哪条限制拦的，模型会原样重试同一条命令。</p>
     */
    public String failureHint(String output) {
        if (!active() || output == null) {
            return null;
        }
        // 逐行看：联网被拦也报 Operation not permitted，那几行算网络，不能再当成写文件被拦
        boolean network = false;
        boolean denied = false;
        for (String line : output.split("\n")) {
            boolean networkLine = NETWORK_FAILURE.matcher(line).find();
            if (networkLine && !settings.networkAllowed()) {
                network = true;
            } else if (line.contains(PERMISSION_DENIED)) {
                denied = true;
            }
        }
        if (!network && !denied) {
            return null;
        }
        List<String> causes = new ArrayList<>();
        if (network) {
            causes.add("沙箱禁止联网，本机端口和代理也连不上");
        }
        if (denied) {
            causes.add("沙箱只允许写项目目录和临时目录（其中 .git/hooks、.git/config、.paicli、.vscode、PAI.md、.env 也不能写），"
                    + "读不到 ~/.ssh 等凭据、项目 .env 和 ~/.paicli，也不能操作沙箱外的进程");
        }
        return "\n\n[沙箱] 这条命令在沙箱里执行，上面的失败很可能是沙箱拦的：" + String.join("；", causes)
                + "。确实需要的话，带 escalate=true 和 reason（为什么需要）重新调用 execute_command，"
                + "申请在沙箱外执行，用户批准后才会执行；不要换一种写法绕过沙箱。";
    }

    /** 拼在 execute_command 工具说明后面，让模型一开始就知道边界在哪。 */
    public String toolDescription() {
        String env = "名字含 KEY/SECRET/TOKEN/PASSWORD 的环境变量不会传给命令。";
        if (!active()) {
            String why = settings.enabled() ? unavailableReason : "用户关闭了沙箱";
            return "命令没有沙箱隔离（" + why + "）；" + env;
        }
        String network = settings.networkAllowed() ? "可以联网" : "不能联网（本机端口也不行）";
        return "命令在沙箱里执行：只能写项目目录和临时目录（.git/hooks、.git/config、.paicli、.vscode、PAI.md、.env 除外），"
                + network + "，读不到 ~/.ssh 等凭据、项目 .env 和 ~/.paicli；" + env
                + "因沙箱失败时结果末尾会注明；确实需要" + (settings.networkAllowed() ? "" : "联网或")
                + "写项目外的文件时，带 escalate=true 和 reason 重新调用，用户批准后在沙箱外执行。";
    }

    /** /policy 里展示的几行。 */
    public List<String> statusLines(Path projectRoot) {
        List<String> lines = new ArrayList<>();
        if (!settings.enabled()) {
            lines.add("命令沙箱: 已关闭（" + PROP_ENABLED + " / " + ENV_ENABLED + "=off）");
        } else if (unavailableReason != null) {
            lines.add("命令沙箱: 未生效（" + unavailableReason + "），命令直接执行");
        } else {
            lines.add("命令沙箱: 已启用（macOS Seatbelt），网络" + (settings.networkAllowed() ? "允许" : "禁止（含本机端口）")
                    + "；申请沙箱外执行每次都要确认");
            lines.add("沙箱可写目录: " + writableRoots(canonical(projectRoot)).stream()
                    .map(Path::toString).collect(Collectors.joining(", ")));
        }
        String allowed = settings.envAllow().isEmpty() ? "" : "（放行: " + String.join(", ", settings.envAllow()) + "）";
        lines.add("命令环境变量: 名字含 KEY/SECRET/TOKEN/PASSWORD 的不传给命令" + allowed);
        return lines;
    }

    public static boolean requestsEscalation(Map<String, String> args) {
        return args != null && "true".equalsIgnoreCase(String.valueOf(args.get("escalate")).trim());
    }

    public static boolean requestsEscalation(String argumentsJson) {
        JsonNode node = parse(argumentsJson);
        JsonNode escalate = node == null ? null : node.get("escalate");
        return escalate != null && "true".equalsIgnoreCase(escalate.asText().trim());
    }

    /** 模型写的申请理由，没写返回 null。 */
    public static String escalationReason(String argumentsJson) {
        JsonNode node = parse(argumentsJson);
        JsonNode reason = node == null ? null : node.get("reason");
        return reason == null || reason.asText().isBlank() ? null : reason.asText().trim();
    }

    private static JsonNode parse(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(argumentsJson);
        } catch (IOException e) {
            return null;
        }
    }

    /** 规范成真实路径（/tmp → /private/tmp）：Seatbelt 按真实路径匹配。不存在的部分接在最近的已有上级后面。 */
    static Path canonical(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Deque<String> missing = new ArrayDeque<>();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing)) {
            if (existing.getFileName() != null) {
                missing.push(existing.getFileName().toString());
            }
            existing = existing.getParent();
        }
        if (existing == null) {
            return absolute;
        }
        try {
            Path resolved = existing.toRealPath();
            for (String segment : missing) {
                resolved = resolved.resolve(segment);
            }
            return resolved;
        } catch (IOException e) {
            return absolute;
        }
    }

    private static boolean insideAny(Path path, List<Path> roots) {
        return roots.stream().anyMatch(path::startsWith);
    }

    private static String setting(String property, String env) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            value = System.getenv(env);
        }
        return value == null ? "" : value.trim();
    }

    private static boolean isOff(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "off", "false", "0", "no", "disabled" -> true;
            default -> false;
        };
    }

    private static boolean isOn(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "on", "true", "1", "yes", "enabled" -> true;
            default -> false;
        };
    }

    private static List<String> splitList(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split("[,;]"))
                .map(String::trim)
                .filter(entry -> !entry.isEmpty())
                .collect(Collectors.toList());
    }

    private static Path expandHome(String entry, Path home) {
        if (entry.equals("~")) {
            return home;
        }
        if (entry.startsWith("~/")) {
            return home.resolve(entry.substring(2));
        }
        return Path.of(entry);
    }

    private static final class Resources {
        static final String BASE_POLICY = load(BASE_POLICY_RESOURCE);
        static final String NETWORK_POLICY = load(NETWORK_POLICY_RESOURCE);

        private static String load(String resource) {
            try (InputStream in = CommandSandbox.class.getResourceAsStream(resource)) {
                if (in == null) {
                    throw new IllegalStateException("沙箱策略文件缺失: " + resource);
                }
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("读取沙箱策略文件失败: " + resource, e);
            }
        }
    }

    /**
     * sandbox-exec 能不能用，整个进程只探测一次：拿真实的基础策略跑一下 /usr/bin/true。
     * 用真实策略而不是一条空策略，是为了让「这版 macOS 不认某条规则」也在这里暴露，而不是每条命令都失败。
     */
    private static final class Availability {
        static final String REASON = probe();

        private static String probe() {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (!os.contains("mac")) {
                return "命令沙箱目前只支持 macOS";
            }
            if (!Files.isExecutable(Path.of(SANDBOX_EXEC))) {
                return "找不到 " + SANDBOX_EXEC;
            }
            try {
                Process process = new ProcessBuilder(SANDBOX_EXEC, "-p", Resources.BASE_POLICY, "/usr/bin/true")
                        .redirectErrorStream(true)
                        .start();
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    return "sandbox-exec 探测超时";
                }
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                if (process.exitValue() != 0) {
                    log.warn("sandbox-exec probe failed: exit={}, output={}", process.exitValue(), output);
                    return "sandbox-exec 无法启用（PaiCLI 本身可能已经运行在另一个沙箱里）：" + output;
                }
                log.info("Command sandbox available (macOS Seatbelt)");
                return null;
            } catch (IOException e) {
                return "sandbox-exec 探测失败: " + e.getMessage();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "sandbox-exec 探测被中断";
            }
        }
    }
}

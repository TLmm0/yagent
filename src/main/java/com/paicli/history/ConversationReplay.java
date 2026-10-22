package com.paicli.history;

import com.paicli.llm.LlmClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 把 {@link ConversationLedger} 的流水回放成一份可以直接塞回 Agent 的 conversationHistory。
 *
 * <p><b>为什么需要它：</b>conversationHistory 只存在于内存里，进程一没就全丢。ledger 一直在
 * 把每条消息 append 到 {@code ~/.paicli/history/raw/<session>.jsonl}，料是齐的，缺的只是读回来的路径——
 * 在此之前那个文件纯粹是审计流水，没有任何代码读过它。</p>
 *
 * <h2>三条不显然的规则</h2>
 * <ol>
 *   <li><b>只回放 {@code mode == "react"}。</b>同一个 ledger 里还混着 {@code plan} 和 {@code subagent}
 *       的消息，它们属于各自独立的 conversationHistory。不过滤的话，子 Agent 的中间过程会被灌进主历史，
 *       而「子 Agent 的过程不回流主上下文」恰恰是它的设计目的。</li>
 *   <li><b>{@code compaction} 事件直接忽略。</b>它只记了压缩前后的条数和 token 数，没有消息体，
 *       重建不出压缩后的样子。忽略的后果是回放出<b>压缩之前</b>的完整历史——比当时活着的那份更全，
 *       而且下一轮循环开头的自动压缩会把它重新收回窗口内，所以这是安全的方向。</li>
 *   <li><b>最终 assistant 回复要丢掉 reasoningContent。</b>活着的那份历史里，带工具调用的 assistant
 *       消息保留 reasoning（DeepSeek / Kimi 要求随下一轮带回），而最后那条纯文本回复是用
 *       {@code Message.assistant(content)} 塞进去的，不带 reasoning。ledger 两者都记了全的，
 *       回放时必须按 event 区分，否则恢复出来的历史比原来多一截推理文本。</li>
 * </ol>
 */
public final class ConversationReplay {

    private static final Logger log = LoggerFactory.getLogger(ConversationReplay.class);

    /** 主 ReAct 循环的 mode 标签。{@code plan} / {@code subagent} 属于别的历史，不能混进来。 */
    public static final String MAIN_MODE = "react";

    /**
     * 长期记忆变化通知的 source 标签。回放时跳过：恢复之后会按当前记忆重新生成完整索引，
     * 旧通知只会和它打架——通知里说「新增了某条」，那条之后可能又被改掉或删掉。
     */
    public static final String MEMORY_UPDATE_SOURCE = "memory_update";

    private static final String EVENT_HISTORY_CLEAR = "history_clear";
    private static final String EVENT_COMPACTION = "compaction";
    private static final String EVENT_ASSISTANT = "assistant";

    private ConversationReplay() {
    }

    /**
     * 回放结果。除了消息本身，还带上几个「回放时发生了什么」的计数，
     * 让命令层能如实告诉用户这份历史和当时那份的差别，而不是假装完全一致。
     */
    public record Result(
            List<LlmClient.Message> messages,
            int clearedTimes,
            int ignoredCompactions,
            int skippedOtherModes) {

        public int restorableMessages() {
            return messages.size();
        }
    }

    /** 一个可回放会话的摘要，用于 {@code /resume} 不带参数时的列表。 */
    public record SessionSummary(
            String sessionId,
            Path file,
            Instant lastModified,
            int userTurns,
            int restorableMessages,
            String preview) {
    }

    public static Result replayFile(Path sessionFile) throws IOException {
        return replay(ConversationLedger.readEntries(sessionFile));
    }

    public static Result replay(List<ConversationLedger.Entry> entries) {
        List<LlmClient.Message> history = new ArrayList<>();
        int cleared = 0;
        int ignoredCompactions = 0;
        int skippedModes = 0;

        List<ConversationLedger.Entry> ordered = new ArrayList<>(entries == null ? List.of() : entries);
        ordered.sort(Comparator.comparingLong(ConversationLedger.Entry::sequence));

        for (ConversationLedger.Entry entry : ordered) {
            if (entry == null) {
                continue;
            }
            if (!MAIN_MODE.equals(entry.mode())) {
                skippedModes++;
                continue;
            }
            if (entry.message() == null) {
                if (EVENT_HISTORY_CLEAR.equals(entry.event())) {
                    // 活着的那份历史在 /clear 时是 clear() 之后再 append 一条新的 system，
                    // 而那条 append 自己也进了 ledger，所以这里清空就够，不用补 system。
                    history.clear();
                    cleared++;
                } else if (EVENT_COMPACTION.equals(entry.event())) {
                    ignoredCompactions++;
                }
                continue;
            }
            if (MEMORY_UPDATE_SOURCE.equals(entry.source())) {
                continue;
            }
            LlmClient.Message message = entry.message();
            if ("system".equals(message.role())) {
                installSystem(history, message);
                continue;
            }
            history.add(normalize(entry.event(), message));
        }
        return new Result(List.copyOf(history), cleared, ignoredCompactions, skippedModes);
    }

    /**
     * 列出可回放的会话，按最后修改时间倒序。
     *
     * <p><b>已知缺口：</b>ledger 的 schema v1 没有记项目路径，所以这里列的是<b>全部项目</b>的会话，
     * 没法按当前项目过滤。preview 取第一条用户输入，用户得靠它认出是哪一段。
     * 要真正解决得给 Entry 加 projectPath 并升 schemaVersion，那是另一件事。</p>
     */
    public static List<SessionSummary> listSessions(Path historyDirectory, int limit) throws IOException {
        Path raw = historyDirectory.toAbsolutePath().normalize().resolve("raw");
        if (!Files.isDirectory(raw)) {
            return List.of();
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(raw)) {
            files = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                    .sorted(Comparator.comparingLong(ConversationReplay::lastModifiedMillis).reversed())
                    .limit(Math.max(1, limit))
                    .toList();
        }
        List<SessionSummary> summaries = new ArrayList<>();
        for (Path file : files) {
            try {
                List<ConversationLedger.Entry> entries = ConversationLedger.readEntries(file);
                Result result = replay(entries);
                if (result.messages().isEmpty()) {
                    continue;
                }
                summaries.add(new SessionSummary(
                        sessionIdOf(file),
                        file,
                        Instant.ofEpochMilli(lastModifiedMillis(file)),
                        countUserTurns(result.messages()),
                        result.restorableMessages(),
                        firstUserInput(result.messages())));
            } catch (IOException | RuntimeException e) {
                // 单个文件坏掉（手工编辑、写到一半被 kill）不该让整个列表不可用。
                log.warn("skipping unreadable ledger file: {}", file, e);
            }
        }
        return List.copyOf(summaries);
    }

    /** 按 sessionId 找到对应文件；支持前缀匹配，唯一命中才返回。 */
    public static Path resolveSession(Path historyDirectory, String sessionIdOrPrefix) throws IOException {
        if (sessionIdOrPrefix == null || sessionIdOrPrefix.isBlank()) {
            return null;
        }
        String needle = sessionIdOrPrefix.trim();
        Path raw = historyDirectory.toAbsolutePath().normalize().resolve("raw");
        if (!Files.isDirectory(raw)) {
            return null;
        }
        List<Path> matches;
        try (Stream<Path> stream = Files.list(raw)) {
            matches = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> sessionIdOf(path).startsWith(needle))
                    .sorted(Comparator.comparingLong(ConversationReplay::lastModifiedMillis).reversed())
                    .toList();
        }
        if (matches.isEmpty()) {
            return null;
        }
        // 前缀撞车时不猜：完全相等的优先，否则让调用方报歧义。
        for (Path match : matches) {
            if (sessionIdOf(match).equals(needle)) {
                return match;
            }
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    public static int countMatches(Path historyDirectory, String sessionIdOrPrefix) throws IOException {
        Path raw = historyDirectory.toAbsolutePath().normalize().resolve("raw");
        if (!Files.isDirectory(raw) || sessionIdOrPrefix == null) {
            return 0;
        }
        String needle = sessionIdOrPrefix.trim();
        try (Stream<Path> stream = Files.list(raw)) {
            return (int) stream
                    .filter(Files::isRegularFile)
                    .filter(path -> sessionIdOf(path).startsWith(needle))
                    .count();
        }
    }

    private static void installSystem(List<LlmClient.Message> history, LlmClient.Message systemMessage) {
        if (history.isEmpty()) {
            history.add(systemMessage);
            return;
        }
        if ("system".equals(history.get(0).role())) {
            history.set(0, systemMessage);
            return;
        }
        history.add(0, systemMessage);
    }

    /**
     * 按 event 还原「当时真正进历史的那个形态」。
     * 只有 {@code assistant}（纯文本收尾）这一种需要剥掉 reasoning——
     * {@code tool_call} 那种是带着 reasoning 进历史的，剥了会破坏 DeepSeek / Kimi 的 thinking 回灌。
     */
    private static LlmClient.Message normalize(String event, LlmClient.Message message) {
        if (EVENT_ASSISTANT.equals(event) && message.reasoningContent() != null) {
            return LlmClient.Message.assistant(message.content());
        }
        return message;
    }

    private static int countUserTurns(List<LlmClient.Message> messages) {
        return (int) messages.stream().filter(m -> "user".equals(m.role())).count();
    }

    private static String firstUserInput(List<LlmClient.Message> messages) {
        return messages.stream()
                .filter(m -> "user".equals(m.role()))
                .map(LlmClient.Message::content)
                .filter(content -> content != null && !content.isBlank())
                .findFirst()
                .map(ConversationReplay::oneLine)
                .orElse("(无用户输入)");
    }

    private static String oneLine(String text) {
        String flattened = text.replaceAll("\\s+", " ").trim();
        // 用户输入前面会被拼上「用户输入：」之类的前缀，展示时剥掉更好认
        if (flattened.startsWith("用户输入：")) {
            flattened = flattened.substring("用户输入：".length()).trim();
        }
        return flattened.length() <= 60 ? flattened : flattened.substring(0, 60) + "…";
    }

    private static String sessionIdOf(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".jsonl") ? name.substring(0, name.length() - ".jsonl".length()) : name;
    }

    private static long lastModifiedMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}

package com.paicli.memory;

import com.paicli.prompt.PromptRepository;

import java.util.Map;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 长期记忆索引构建器 —— 注入的是索引，不是检索结果。
 *
 * <p>取代了原先的 {@code MemoryRetriever}：老实现用「关键词匹配 × 时间衰减」打分挑记忆，
 * 而 {@code matchedWords == 0} 直接返回 0 意味着查询词一个都没字面出现在记忆里，
 * 这条记忆就永远召回不到。记忆查询天生模糊——用户说「上次那个发布的事」，
 * 记忆里写的是「生产环境用蓝绿部署」，零词重叠，检索不出来。</p>
 *
 * <p>现在改成把全部可见记忆的索引注入 system prompt，由**模型**判断哪条相关，
 * 需要全文时调 {@code recall_memory}。做语义跳跃是模型最擅长的事，而算法最不擅长。
 * 这也是仓库既有的模式：图片剪枝后留 {@code [Image: source: ...]} 指针按需重读。</p>
 *
 * <p>短条目（token ≤ {@link #INLINE_CONTENT_MAX_TOKENS}）整条进索引，模型不需要再调工具；
 * 只有长条目才截断成摘要并标注，所以常态下额外调用是零。</p>
 */
public class MemoryIndexBuilder {

    /** 内容不超过这个 token 数时索引行直接给全文，模型无需再调 recall_memory。 */
    static final int INLINE_CONTENT_MAX_TOKENS = 60;

    /** 超长条目截断成摘要时保留的字符数。 */
    private static final int SUMMARY_MAX_CHARS = 80;

    /** 需要调 recall_memory 才能拿到全文的标记。 */
    static final String EXPAND_MARKER = "[需展开]";

    private final LongTermMemory longTermMemory;

    public MemoryIndexBuilder(LongTermMemory longTermMemory) {
        this.longTermMemory = longTermMemory;
    }

    /**
     * 构建注入 system prompt 的长期记忆索引。
     *
     * <p>不接收 query —— 相关性判断交给模型，不在这里预先过滤。</p>
     *
     * @param maxTokens  索引的 token 预算
     * @param projectKey 当前项目标识，决定 project scope 记忆的可见性
     * @return 索引文本；没有可见记忆时返回空串
     */
    public String buildMemoryIndex(int maxTokens, String projectKey) {
        return buildMemoryIndex(visibleEntries(projectKey), maxTokens);
    }

    /**
     * 用已经按当前项目筛好的条目生成索引。{@link MemoryIndexSnapshot} 生成索引和比对变化用同一份条目，
     * 免得两次读盘之间别的进程写进一条：索引里已经有了，比对时又被当成新增再通知一遍。
     */
    String buildMemoryIndex(List<MemoryEntry> visible, int maxTokens) {
        if (visible.isEmpty()) {
            return "";
        }
        List<MemoryEntry> ordered = visible.stream()
                // 预算不够时从末尾截，排序就是保留的优先级。偏好（user / feedback）在前：它们要模型主动遵守，
                // 只按修改时间排的话，早早定下、一直没改过的偏好反而最先被截；项目事实和外部链接多是用到时才要，
                // 截掉了还能用 recall_memory 搜到。同一类里当前项目的在前（与当前工作更相关），再按最近修改的在前
                .sorted(Comparator
                        .comparing((MemoryEntry entry) -> !isPreference(entry))
                        .thenComparing(entry -> "global".equals(LongTermMemory.scopeOf(entry)))
                        .thenComparing(MemoryEntry::getUpdatedAt, Comparator.reverseOrder()))
                .toList();

        StringBuilder context = new StringBuilder(PromptRepository.renderBuiltinRequired("injections/memory-index.md",
                Map.of("expandMarker", EXPAND_MARKER)));
        appendLines(context, ordered, maxTokens);
        context.append('\n');
        return context.toString();
    }

    /**
     * 这段对话开始之后新增或改过的条目，写成追加在对话里的通知（见 {@link MemoryIndexSnapshot}）；没有时返回空串。
     * 行的写法和索引一样，按修改时间从早到晚排，条目太多时同样按预算截断。
     */
    String buildUpdateNotice(List<MemoryEntry> changed, int maxTokens) {
        if (changed.isEmpty()) {
            return "";
        }
        List<MemoryEntry> ordered = changed.stream()
                .sorted(Comparator.comparing(MemoryEntry::getUpdatedAt))
                .toList();
        StringBuilder notice = new StringBuilder(PromptRepository.renderBuiltinRequired("injections/memory-update.md",
                Map.of("expandMarker", EXPAND_MARKER)));
        appendLines(notice, ordered, maxTokens);
        return notice.toString().trim();
    }

    private static void appendLines(StringBuilder out, List<MemoryEntry> entries, int maxTokens) {
        int usedTokens = 0;
        int rendered = 0;
        for (MemoryEntry entry : entries) {
            String line = indexLine(entry);
            int lineTokens = MemoryEntry.estimateTokens(line);
            if (rendered > 0 && usedTokens + lineTokens > maxTokens) {
                // 预算耗尽就停：后面的条目由尾部提示告知，仍可用 recall_memory 的 query 参数够到，
                // 不是静默丢弃。
                break;
            }
            out.append(line).append('\n');
            usedTokens += lineTokens;
            rendered++;
        }

        int omitted = entries.size() - rendered;
        if (omitted > 0) {
            out.append("\n另有 ").append(omitted)
                    .append(" 条未列出，可用 recall_memory 的 query 参数搜索。\n");
        }
    }

    /**
     * 单条索引行：{@code - `id` [scope · 最后更新日期] 内容或摘要}。
     *
     * <p>id 用反引号包住，模型照抄进 recall_memory / save_memory 的 replaces 时不容易带上多余标点。
     * 日期让模型分得出新旧：两条说法矛盾时以新的为准，太久没动的版本、配置类记忆先核实再用。</p>
     */
    private static String indexLine(MemoryEntry entry) {
        StringBuilder line = new StringBuilder("- `").append(entry.getId()).append("` ")
                .append(label(entry)).append(' ');

        String content = entry.getContent() == null ? "" : entry.getContent().trim();
        if (MemoryEntry.estimateTokens(content) <= INLINE_CONTENT_MAX_TOKENS) {
            return line.append(singleLine(content)).toString();
        }
        return line.append(EXPAND_MARKER).append(' ').append(summarize(entry, content)).toString();
    }

    /**
     * 长条目的摘要：优先用写入时模型给的 {@code summary}，没有才截断内容。
     */
    private static String summarize(MemoryEntry entry, String content) {
        String summary = entry.getMetadata().get("summary");
        if (summary != null && !summary.isBlank()) {
            return singleLine(summary.trim());
        }
        String flattened = singleLine(content);
        if (flattened.length() <= SUMMARY_MAX_CHARS) {
            return flattened;
        }
        return flattened.substring(0, SUMMARY_MAX_CHARS) + "…";
    }

    /**
     * {@code [scope · 最后更新日期]}，索引行、召回结果和 save_memory 的候选列表用同一个写法。
     * 写绝对日期不写「3 天前」：索引在 system prompt 里，相对时间每天变，会打掉提示词缓存。
     */
    static String label(MemoryEntry entry) {
        return "[" + LongTermMemory.scopeOf(entry) + " · " + MemoryEntry.formatDate(entry.getUpdatedAt()) + "]";
    }

    /** user / feedback：模型每次都要主动遵守的偏好，不是用到时才查的事实。 */
    private static boolean isPreference(MemoryEntry entry) {
        return entry.getType() == MemoryEntry.MemoryType.USER
                || entry.getType() == MemoryEntry.MemoryType.FEEDBACK;
    }

    /** 索引是一行一条，内容里的换行会破坏结构。 */
    private static String singleLine(String text) {
        return text.replaceAll("\\s*\\R\\s*", " ");
    }

    /** 当前项目看得见的全部条目（global + 本项目），不排序、不按预算截断。 */
    public List<MemoryEntry> visibleEntries(String projectKey) {
        List<MemoryEntry> visible = new ArrayList<>();
        for (MemoryEntry entry : longTermMemory.getAll()) {
            if (LongTermMemory.isVisibleInProject(entry, projectKey)) {
                visible.add(entry);
            }
        }
        return visible;
    }
}

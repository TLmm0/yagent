package com.paicli.memory;

import com.paicli.llm.LlmClient;
import com.paicli.context.ContextProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Memory 管理器 - Memory 系统的门面类
 *
 * 统一管理长期记忆、索引构建与 token 预算，
 * 为 Agent 提供简洁的记忆存取接口。
 */
public class MemoryManager {
    /** recall_memory 的 query 模式一次最多返回多少条，防止把预算撑爆。 */
    private static final int RECALL_QUERY_LIMIT = 10;

    private static final Logger log = LoggerFactory.getLogger(MemoryManager.class);
    private final LongTermMemory longTermMemory;
    private final MemoryIndexBuilder indexBuilder;
    private final MemoryIndexSnapshot indexSnapshot = new MemoryIndexSnapshot();
    private TokenBudget tokenBudget;
    private ContextProfile contextProfile;
    private String currentProject;

    public MemoryManager(LlmClient llmClient) {
        this(llmClient, ContextProfile.from(llmClient), null);
    }

    /**
     * @param llmClient      LLM 客户端（用于压缩时的摘要生成）
     * @param shortTermBudget 短期记忆 token 预算
     * @param contextWindow  模型上下文窗口大小
     */
    public MemoryManager(LlmClient llmClient, int shortTermBudget, int contextWindow) {
        this(llmClient, shortTermBudget, contextWindow, null);
    }

    public MemoryManager(LlmClient llmClient, int shortTermBudget, int contextWindow, LongTermMemory longTermMemory) {
        this(llmClient, ContextProfile.custom(contextWindow, shortTermBudget), longTermMemory);
    }

    private MemoryManager(LlmClient llmClient, ContextProfile contextProfile, LongTermMemory longTermMemory) {
        this.contextProfile = contextProfile;
        this.longTermMemory = longTermMemory != null ? longTermMemory : new LongTermMemory();
        this.indexBuilder = new MemoryIndexBuilder(this.longTermMemory);
        this.tokenBudget = new TokenBudget(contextProfile.maxContextWindow());
        this.currentProject = defaultProjectKey();
    }

    public void setLlmClient(LlmClient llmClient) {
        applyContextProfile(ContextProfile.from(llmClient));
    }

    public void applyContextProfile(ContextProfile contextProfile) {
        this.contextProfile = contextProfile;
        this.tokenBudget = new TokenBudget(contextProfile.maxContextWindow());
        // 窗口变了，索引预算跟着变；换了模型提示词缓存也用不上了，下一轮按新预算重新生成
        indexSnapshot.invalidate();
    }

    public void setProjectPath(String projectPath) {
        if (projectPath == null || projectPath.isBlank()) {
            return;
        }
        this.currentProject = normalizeProjectKey(projectPath);
    }

    /**
     * 存储关键事实到长期记忆
     */
    public SaveOutcome storeFact(String fact) {
        return storeFact(fact, "project");
    }

    public SaveOutcome storeFact(String fact, String scope) {
        return storeFact(fact, scope, null, null);
    }

    /**
     * 直接写入（完全重复的跳过）。内容相近的已有条目只放进结果里提示，不拦——
     * 用户 /save 和代码路径（浏览器登录态提示）走这里，人已经拿定了主意，告诉他有旧说法就够了。
     *
     * @param summary 可选的一行摘要，进「长期记忆索引」时优先用它，比按字符截断内容准
     * @param type    记忆类型（user / feedback / project / reference），非法或缺省时归到 project
     */
    public SaveOutcome storeFact(String fact, String scope, String summary, String type) {
        return store(fact, scope, summary, type, LongTermMemory.SimilarPolicy.REPORT);
    }

    /**
     * 冲突更新：新说法取代 {@code ids} 列出的已有记忆——第一条原地改写（id、创建时间不变，旧内容进修订历史），
     * 其余几条并进来后删除。只改得到当前项目看得见的条目。
     *
     * <p>{@code scope} / {@code type} 不给就沿用旧条目的：更新一条 global 偏好时漏写 scope，
     * 不该让它悄悄变成只有当前项目看得见。{@code summary} 不给就去掉——内容变了，旧摘要多半对不上。</p>
     */
    public SaveOutcome replaceFact(List<String> ids, String fact, String scope, String summary, String type) {
        LongTermMemory.ReplaceResult result = longTermMemory.replace(ids, currentProject, target -> {
            String nextScope = scope == null || scope.isBlank() ? LongTermMemory.scopeOf(target) : normalizeScope(scope);
            MemoryEntry.MemoryType parsedType = MemoryEntry.MemoryType.parseOrNull(type);
            MemoryEntry.MemoryType nextType = parsedType != null ? parsedType : target.getType();
            return new LongTermMemory.Draft(fact, nextType, metadataFor(nextScope, summary, target.getMetadata()));
        });
        if (!result.applied()) {
            return new SaveOutcome(SaveOutcome.Status.NOT_FOUND, null, null, List.of(), result.missing());
        }
        return new SaveOutcome(SaveOutcome.Status.UPDATED, result.updated(), result.previous(),
                result.merged(), result.missing());
    }

    /**
     * {@code save_memory} 工具的入口，返回给模型看的结果。
     *
     * <p>{@code replaces} 有三种取值。给了 id：冲突更新那几条。{@code none}：模型确认是一条新事实，直接写。
     * 不给：有内容相近的已有条目就<b>不写入</b>，把它们列给模型，让它说清是更新还是新事实再调一次。
     * 模型存之前本该对照索引自己判断，这道拦截给它漏看（或索引被预算截断、没列全）时兜底；
     * 只在真有相近条目时多一轮工具调用，比悄悄存下两条互相矛盾的记忆便宜得多。</p>
     */
    public String saveFromTool(String fact, String scope, String summary, String type, String replaces) {
        List<String> ids = parseReplaces(replaces);
        SaveOutcome outcome;
        if (ids == null) {
            outcome = store(fact, scope, summary, type, LongTermMemory.SimilarPolicy.HOLD);
        } else if (ids.isEmpty()) {
            outcome = store(fact, scope, summary, type, LongTermMemory.SimilarPolicy.IGNORE);
        } else {
            outcome = replaceFact(ids, fact, scope, summary, type);
        }
        rememberToolWrite(outcome);
        return outcome.forModel();
    }

    /**
     * 模型自己写的，工具结果里已经有原文：记为模型已知，下一轮不再追加变化通知。
     * 合并更新时删掉的几条同样已经交代过，不当成别处删除去重新生成索引。
     */
    private void rememberToolWrite(SaveOutcome outcome) {
        switch (outcome.status()) {
            case SAVED -> indexSnapshot.markKnown(outcome.entry());
            case UPDATED -> {
                indexSnapshot.markKnown(outcome.entry());
                outcome.related().forEach(merged -> indexSnapshot.forget(merged.getId()));
            }
            default -> {
            }
        }
    }

    /**
     * 解析 {@code replaces}：空 → null（没表态）；{@code none} / {@code new} → 空列表（确认新增）；
     * 其余按逗号拆成 id，顺手去掉模型从索引里照抄带上的反引号。
     */
    static List<String> parseReplaces(String replaces) {
        if (replaces == null || replaces.isBlank()) {
            return null;
        }
        String trimmed = replaces.trim().toLowerCase(Locale.ROOT);
        if (trimmed.equals("none") || trimmed.equals("new")) {
            return List.of();
        }
        List<String> ids = Arrays.stream(replaces.split(","))
                .map(id -> id.replace("`", "").trim())
                .filter(id -> !id.isEmpty())
                .distinct()
                .toList();
        return ids.isEmpty() ? null : ids;
    }

    private SaveOutcome store(String fact, String scope, String summary, String type,
                              LongTermMemory.SimilarPolicy policy) {
        MemoryEntry entry = new MemoryEntry(
                "fact-" + UUID.randomUUID().toString().substring(0, 8),
                fact,
                MemoryEntry.MemoryType.parseOrDefault(type),
                metadataFor(normalizeScope(scope), summary, Map.of("source", "fact")),
                MemoryEntry.estimateTokens(fact)
        );
        LongTermMemory.StoreResult result = longTermMemory.store(entry, policy);
        return switch (result.outcome()) {
            case STORED -> new SaveOutcome(SaveOutcome.Status.SAVED, result.entry(), null, result.similar(), List.of());
            case DUPLICATE -> new SaveOutcome(SaveOutcome.Status.DUPLICATE, result.entry(), null, List.of(), List.of());
            case HELD -> new SaveOutcome(SaveOutcome.Status.HELD, null, null, result.similar(), List.of());
        };
    }

    private Map<String, String> metadataFor(String scope, String summary, Map<String, String> base) {
        Map<String, String> metadata = new LinkedHashMap<>(base);
        metadata.putIfAbsent("source", "fact");
        metadata.put("scope", scope);
        if ("global".equals(scope)) {
            metadata.remove("project");
        } else {
            metadata.put("project", currentProject);
        }
        if (summary != null && !summary.isBlank()) {
            metadata.put("summary", summary.trim());
        } else {
            metadata.remove("summary");
        }
        return metadata;
    }

    /** 最近改过的在前。 */
    public List<MemoryEntry> listLongTerm() {
        return longTermMemory.getAll().stream()
                .sorted(Comparator.comparing(MemoryEntry::getUpdatedAt).reversed())
                .toList();
    }

    public List<MemoryEntry> searchLongTerm(String query, int limit) {
        return longTermMemory.search(query, limit, currentProject);
    }

    public boolean deleteLongTerm(String id) {
        return longTermMemory.delete(id);
    }

    /**
     * 每轮开头调用：这一轮 system prompt 用的长期记忆索引，以及这段对话开始后新增、改过的条目写成的通知。
     *
     * <p>索引同一段对话里不变，记忆中途的变化走通知，免得 system prompt 一变、整段历史的提示词缓存跟着作废，
     * 见 {@link MemoryIndexSnapshot}。索引不接收 query：相关性判断交给模型，不做算法预筛——
     * 老实现按关键词打分挑记忆，查询词与记忆用词不重叠时永远召回不到。</p>
     */
    public MemoryIndexSnapshot.Refresh refreshMemoryIndex(int maxTokens) {
        return indexSnapshot.refresh(indexBuilder.visibleEntries(currentProject),
                visible -> indexBuilder.buildMemoryIndex(visible, maxTokens),
                changed -> indexBuilder.buildUpdateNotice(changed, maxTokens));
    }

    /** 下一轮重新生成索引。/clear、/resume、压缩之后调用：这些时候提示词缓存本来就要作废。 */
    public void resetMemoryIndex() {
        indexSnapshot.invalidate();
    }

    /** {@code recall_memory} 的 ids 模式：按 id 取全文，跳过不存在或当前项目不可见的 id。 */
    public List<MemoryEntry> recallByIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<MemoryEntry> found = new ArrayList<>();
        for (String id : ids) {
            if (id == null || id.isBlank()) {
                continue;
            }
            longTermMemory.retrieve(id.trim())
                    .filter(entry -> LongTermMemory.isVisibleInProject(entry, currentProject))
                    .ifPresent(found::add);
        }
        return found;
    }

    /** {@code recall_memory} 的 query 模式：给索引里被预算截断的条目兜底。 */
    public List<MemoryEntry> recallByQuery(String query, int limit) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        return longTermMemory.search(query, limit, currentProject);
    }

    /** {@code recall_memory} 工具用的文本形式，找不到时返回空串。 */
    public String recallTextByIds(List<String> ids) {
        return renderRecalled(recallByIds(ids));
    }

    public String recallTextByQuery(String query) {
        return renderRecalled(recallByQuery(query, RECALL_QUERY_LIMIT));
    }

    private static String renderRecalled(List<MemoryEntry> entries) {
        if (entries.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("长期记忆 ").append(entries.size()).append(" 条:\n");
        for (MemoryEntry entry : entries) {
            sb.append("\n- `").append(entry.getId()).append("` ").append(MemoryIndexBuilder.label(entry)).append("\n  ")
                    .append(entry.getContent()).append('\n');
            if (!entry.getRevisions().isEmpty()) {
                // 被取代的旧说法也给出来：用户问「之前定的是什么」时答得上，模型也看得出这条改过
                sb.append("  更早的说法（旧→新）:\n");
                for (MemoryEntry.Revision revision : entry.getRevisions()) {
                    sb.append("  - ").append(MemoryEntry.formatDate(revision.recordedAt())).append(": ")
                            .append(revision.content()).append('\n');
                }
            }
        }
        return sb.toString();
    }


    /**
     * 记录 token 使用
     */
    public void recordTokenUsage(int inputTokens, int outputTokens) {
        tokenBudget.recordUsage(inputTokens, outputTokens);
    }

    public void recordTokenUsage(int inputTokens, int outputTokens, int cachedInputTokens) {
        tokenBudget.recordUsage(inputTokens, outputTokens, cachedInputTokens);
    }

    /**
     * 清空长期记忆
     */
    public void clearLongTerm() {
        longTermMemory.clear();
    }

    /**
     * 获取记忆系统的整体状态
     */
    public String getSystemStatus() {
        return "上下文策略: " + contextProfile.summary() + "\n" +
                longTermMemory.getStatusSummary() + "\n" +
                tokenBudget.getUsageReport();
    }

    // Getter
    public LongTermMemory getLongTermMemory() { return longTermMemory; }
    public TokenBudget getTokenBudget() { return tokenBudget; }
    public ContextProfile getContextProfile() { return contextProfile; }

    public String getCurrentProject() { return currentProject; }

    private static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return "project";
        }
        String normalized = scope.trim().toLowerCase();
        return "global".equals(normalized) ? "global" : "project";
    }

    private static String defaultProjectKey() {
        return normalizeProjectKey(System.getProperty("user.dir"));
    }

    private static String normalizeProjectKey(String path) {
        try {
            Path candidate = Path.of(path).toAbsolutePath().normalize();
            if (java.nio.file.Files.exists(candidate)) {
                return candidate.toRealPath().toString();
            }
            return candidate.toString();
        } catch (Exception e) {
            return Path.of(path).toAbsolutePath().normalize().toString();
        }
    }

    /**
     * 一次保存的结果。{@link #forModel()} 是 save_memory 返回给模型的话，{@link #forUser()} 是 /save 的回显。
     *
     * @param entry    SAVED / UPDATED：写进去的那条；DUPLICATE：已有的那条；其余为 null
     * @param previous UPDATED：更新前的那一版
     * @param related  SAVED / HELD：内容相近、可能是同一件事的已有条目；UPDATED：并进来删掉的条目
     * @param missing  UPDATED / NOT_FOUND：找不到或当前项目看不到的 id
     */
    public record SaveOutcome(Status status, MemoryEntry entry, MemoryEntry previous,
                              List<MemoryEntry> related, List<String> missing) {

        public enum Status {
            /** 新增了一条 */
            SAVED,
            /** 已有同样的内容，没有重复写 */
            DUPLICATE,
            /** 有内容相近的已有条目，等说清是更新还是新增，没有写 */
            HELD,
            /** 按 replaces 更新了已有条目 */
            UPDATED,
            /** 要更新的 id 一个都找不到，什么都没改 */
            NOT_FOUND
        }

        public String forModel() {
            return switch (status) {
                case SAVED -> "💾 已保存到长期记忆(" + LongTermMemory.scopeOf(entry) + ") `" + entry.getId() + "`: "
                        + entry.getContent();
                case DUPLICATE -> "长期记忆里已有相同的内容 `" + entry.getId() + "`（"
                        + MemoryEntry.formatDate(entry.getUpdatedAt()) + "），没有重复保存。";
                case HELD -> {
                    StringBuilder sb = new StringBuilder("没有保存：长期记忆里已有内容相近的条目，先判断它们和这条是不是同一件事——\n");
                    for (MemoryEntry similar : related) {
                        sb.append("- `").append(similar.getId()).append("` ").append(MemoryIndexBuilder.label(similar)).append(' ')
                                .append(similar.getContent()).append('\n');
                    }
                    sb.append("同一件事、说法变了（版本、配置、偏好改了，或者之前记错了）：带上 replaces=<那条的 id> 重新调用，")
                            .append("旧内容会被替换，并留在修订历史里。\n")
                            .append("不是同一件事、两条都该留：带上 replaces=none 重新调用。");
                    yield sb.toString();
                }
                case UPDATED -> {
                    StringBuilder sb = new StringBuilder("♻️ 已更新长期记忆(").append(LongTermMemory.scopeOf(entry))
                            .append(") `").append(entry.getId()).append("`: ").append(entry.getContent());
                    if (!MemoryDeduplicator.sameContent(previous.getContent(), entry.getContent())) {
                        sb.append("\n原来是（").append(MemoryEntry.formatDate(previous.getUpdatedAt()))
                                .append(" 记录）: ").append(previous.getContent());
                    }
                    if (!related.isEmpty()) {
                        sb.append("\n一并合并、删除了: ").append(related.stream()
                                .map(merged -> "`" + merged.getId() + "`")
                                .collect(Collectors.joining("、")));
                    }
                    if (!missing.isEmpty()) {
                        sb.append("\n这些 id 没找到，没有处理: ").append(String.join(", ", missing));
                    }
                    yield sb.toString();
                }
                case NOT_FOUND -> "没有更新任何记忆：找不到 id 为 " + String.join(", ", missing)
                        + " 的长期记忆，或者它不属于当前项目。照抄索引里反引号内的 id 重试；要新增一条就把 replaces 设为 none。";
            };
        }

        public String forUser() {
            return switch (status) {
                case SAVED -> {
                    StringBuilder sb = new StringBuilder("💾 已保存到长期记忆(").append(LongTermMemory.scopeOf(entry))
                            .append("): ").append(entry.getContent()).append("（").append(entry.getId()).append("）");
                    if (!related.isEmpty()) {
                        sb.append("\n⚠️ 已有内容相近的记忆，可能是同一件事的旧说法：");
                        appendForUser(sb, related);
                        String id = related.size() == 1 ? related.get(0).getId() : "<id>";
                        sb.append("\n   新内容取代了旧的：/save --replace ").append(id)
                                .append(" <新内容>（保留修改记录），或 /memory delete ").append(id);
                    }
                    yield sb.toString();
                }
                case DUPLICATE -> "📎 已有相同的长期记忆 " + entry.getId() + "（"
                        + MemoryEntry.formatDate(entry.getUpdatedAt()) + "），没有重复保存";
                case HELD -> {
                    StringBuilder sb = new StringBuilder("⏸ 没有保存：已有内容相近的记忆");
                    appendForUser(sb, related);
                    sb.append("\n   是更新就用 /save --replace <id> <新内容>");
                    yield sb.toString();
                }
                case UPDATED -> {
                    StringBuilder sb = new StringBuilder("♻️ 已更新长期记忆(").append(LongTermMemory.scopeOf(entry))
                            .append(") ").append(entry.getId()).append(": ").append(entry.getContent());
                    if (!MemoryDeduplicator.sameContent(previous.getContent(), entry.getContent())) {
                        sb.append("\n   原来（").append(MemoryEntry.formatDate(previous.getUpdatedAt())).append("）: ")
                                .append(previous.getContent());
                    }
                    if (!related.isEmpty()) {
                        sb.append("\n   一并合并、删除了: ").append(related.stream()
                                .map(MemoryEntry::getId).collect(Collectors.joining("、")));
                    }
                    if (!missing.isEmpty()) {
                        sb.append("\n   没找到、没有处理: ").append(String.join(", ", missing));
                    }
                    yield sb.toString();
                }
                case NOT_FOUND -> "❌ 没有找到长期记忆 " + String.join(", ", missing) + "（或它不属于当前项目），什么都没改";
            };
        }

        private static void appendForUser(StringBuilder sb, List<MemoryEntry> entries) {
            for (MemoryEntry entry : entries) {
                sb.append("\n   - ").append(entry.getId()).append(" · ")
                        .append(MemoryEntry.formatDate(entry.getUpdatedAt())).append(" · ").append(entry.getContent());
            }
        }
    }
}

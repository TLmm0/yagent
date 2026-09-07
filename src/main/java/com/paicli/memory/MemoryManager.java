package com.paicli.memory;

import com.paicli.llm.LlmClient;
import com.paicli.context.ContextProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
    public void storeFact(String fact) {
        storeFact(fact, "project");
    }

    public void storeFact(String fact, String scope) {
        storeFact(fact, scope, null, null);
    }

    /**
     * @param summary 可选的一行摘要，进「长期记忆索引」时优先用它，比按字符截断内容准
     * @param type    记忆类型（user / feedback / project / reference），非法或缺省时归到 project
     */
    public void storeFact(String fact, String scope, String summary, String type) {
        String normalizedScope = normalizeScope(scope);
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("source", "fact");
        metadata.put("scope", normalizedScope);
        if (!"global".equals(normalizedScope)) {
            metadata.put("project", currentProject);
        }
        if (summary != null && !summary.isBlank()) {
            metadata.put("summary", summary.trim());
        }
        MemoryEntry entry = new MemoryEntry(
                "fact-" + UUID.randomUUID().toString().substring(0, 8),
                fact,
                MemoryEntry.MemoryType.parseOrDefault(type),
                metadata,
                MemoryEntry.estimateTokens(fact)
        );
        longTermMemory.store(entry);
    }

    public List<MemoryEntry> listLongTerm() {
        return longTermMemory.getAll();
    }

    public List<MemoryEntry> searchLongTerm(String query, int limit) {
        return longTermMemory.search(query, limit, currentProject);
    }

    public boolean deleteLongTerm(String id) {
        return longTermMemory.delete(id);
    }

    /**
     * 构建用于 LLM 的记忆上下文
     */
    /**
     * 构建注入 system prompt 的长期记忆索引。
     *
     * <p>不接收 query：相关性判断交给模型，不再做算法预筛。老实现按关键词打分挑记忆，
     * 查询词与记忆用词不重叠时永远召回不到。</p>
     */
    public String buildMemoryIndex(int maxTokens) {
        return indexBuilder.buildMemoryIndex(maxTokens, currentProject);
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
            sb.append("\n- `").append(entry.getId()).append("` [")
                    .append(LongTermMemory.scopeOf(entry)).append("]\n  ")
                    .append(entry.getContent()).append('\n');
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
}

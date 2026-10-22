package com.paicli.memory;

import java.util.List;
import java.util.Optional;

/**
 * Memory 接口 - 记忆系统的统一抽象
 *
 * 当前唯一的实现是 {@link LongTermMemory}：跨对话持久化的关键信息，如用户偏好、项目事实。
 * 短期记忆（与 conversationHistory 并行的「记事本」）已于 2026-09-07 删除——
 * 当前对话的上下文由 Agent 的 conversationHistory 直接承担，不需要第二份副本。
 */
public interface Memory {
    /**
     * 存储一条记忆
     *
     * @return 库里对应的那条：新写入的这条，或者已有的重复条目（此时没有重复写入）
     */
    MemoryEntry store(MemoryEntry entry);

    /**
     * 根据ID检索记忆
     */
    Optional<MemoryEntry> retrieve(String id);

    /**
     * 搜索相关记忆
     */
    List<MemoryEntry> search(String query, int limit);

    /**
     * 获取所有记忆
     */
    List<MemoryEntry> getAll();

    /**
     * 删除指定记忆
     */
    boolean delete(String id);

    /**
     * 清空所有记忆
     */
    void clear();

    /**
     * 获取当前记忆的 token 总数
     */
    int getTokenCount();

    /**
     * 获取记忆条数
     */
    int size();
}

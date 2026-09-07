package com.paicli.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentRoleTest {

    /**
     * 目前只有 spawn_agent 的 explorer 一种角色。
     * 枚举保留下来是因为再加一类子 Agent（比如只读调研）时这里是自然的扩展点。
     */
    @Test
    void shouldHaveOnlyExplorerRole() {
        AgentRole[] roles = AgentRole.values();
        assertEquals(1, roles.length);
        assertSame(AgentRole.EXPLORER, roles[0]);
    }

    /**
     * 角色显示名正确。
     */
    @Test
    void shouldHaveCorrectDisplayNames() {
        assertEquals("探索者", AgentRole.EXPLORER.getDisplayName());
    }

    /**
     * 每个角色都有非空描述（会进提示词）。
     */
    @Test
    void shouldHaveNonEmptyDescriptions() {
        for (AgentRole role : AgentRole.values()) {
            assertFalse(role.getDescription().isEmpty(),
                    role.name() + " should have a non-empty description");
        }
    }

    /**
     * 按名字反查角色。
     */
    @Test
    void shouldValueOfByName() {
        assertSame(AgentRole.EXPLORER, AgentRole.valueOf("EXPLORER"));
    }
}

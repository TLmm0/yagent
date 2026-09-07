package com.paicli.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentMessageTest {

    /**
     * 构造任务消息。
     */
    @Test
    void shouldCreateTaskMessage() {
        AgentMessage msg = AgentMessage.task("orchestrator", "分析代码结构");
        assertEquals("orchestrator", msg.fromAgent());
        assertNull(msg.fromRole());
        assertEquals("分析代码结构", msg.content());
        assertEquals(AgentMessage.Type.TASK, msg.type());
    }

    /**
     * 构造结果消息。
     */
    @Test
    void shouldCreateResultMessage() {
        AgentMessage msg = AgentMessage.result("explorer-1", AgentRole.EXPLORER, "代码结构如下...");
        assertEquals("explorer-1", msg.fromAgent());
        assertEquals(AgentRole.EXPLORER, msg.fromRole());
        assertEquals("代码结构如下...", msg.content());
        assertEquals(AgentMessage.Type.RESULT, msg.type());
    }

    /**
     * 构造错误消息。
     */
    @Test
    void shouldCreateErrorMessage() {
        AgentMessage msg = AgentMessage.error("explorer-1", AgentRole.EXPLORER, "LLM 调用失败: 500");
        assertEquals("explorer-1", msg.fromAgent());
        assertEquals(AgentRole.EXPLORER, msg.fromRole());
        assertEquals("LLM 调用失败: 500", msg.content());
        assertEquals(AgentMessage.Type.ERROR, msg.type());
    }

    /**
     * 消息类型恰好三种。
     * 数量断言：新增类型时强制回来同步这里，避免漏处理分支。
     */
    @Test
    void shouldHaveThreeMessageTypes() {
        AgentMessage.Type[] types = AgentMessage.Type.values();
        assertEquals(3, types.length);
    }

    /**
     * 按名字反查消息类型。
     */
    @Test
    void shouldValueOfTypeByName() {
        assertSame(AgentMessage.Type.TASK, AgentMessage.Type.valueOf("TASK"));
        assertSame(AgentMessage.Type.RESULT, AgentMessage.Type.valueOf("RESULT"));
        assertSame(AgentMessage.Type.ERROR, AgentMessage.Type.valueOf("ERROR"));
    }
}

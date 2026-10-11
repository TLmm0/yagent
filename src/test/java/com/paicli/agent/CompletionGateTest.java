package com.paicli.agent;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompletionGateTest {

    private static final List<LlmClient.Tool> TOOLS = List.of(
            new LlmClient.Tool("read_file", "read", JsonNodeFactory.instance.objectNode()),
            new LlmClient.Tool("write_file", "write", JsonNodeFactory.instance.objectNode()),
            new LlmClient.Tool("execute_command", "exec", JsonNodeFactory.instance.objectNode()));

    private static CompletionGate gate(CompletionGate.Rule... rules) {
        return new CompletionGate(EnumSet.copyOf(Set.of(rules)), CompletionGate.DEFAULT_MAX_INTERVENTIONS);
    }

    private static CompletionGate.Facts facts(String content, String... invoked) {
        return CompletionGate.Facts.of(content, Set.of(invoked), TOOLS);
    }

    // ---------- EMPTY_RESPONSE ----------

    @Test
    void emptyContentWithoutToolCallsIsRejected() {
        CompletionGate gate = gate(CompletionGate.Rule.EMPTY_RESPONSE);
        CompletionGate.Decision decision = gate.evaluate(facts("   "));
        assertFalse(decision.accepted());
        assertEquals(CompletionGate.Rule.EMPTY_RESPONSE, decision.rule());
        assertTrue(decision.instruction().contains("不要返回空内容"));
        assertEquals("completion_gate_empty_response", decision.actorTag());
    }

    /** 每条规则只拦一次：模型第二次仍然交白卷就放它走，否则闸门自己变成死循环。 */
    @Test
    void eachRuleFiresAtMostOncePerRun() {
        CompletionGate gate = gate(CompletionGate.Rule.EMPTY_RESPONSE);
        assertFalse(gate.evaluate(facts("")).accepted());
        assertTrue(gate.evaluate(facts("")).accepted());
    }

    // ---------- TEXTUAL_TOOL_CALL ----------

    @Test
    void bareJsonToolCallInContentIsRejected() {
        CompletionGate gate = gate(CompletionGate.Rule.TEXTUAL_TOOL_CALL);
        CompletionGate.Decision decision = gate.evaluate(
                facts("{\"name\": \"read_file\", \"arguments\": {\"path\": \"pom.xml\"}}"));
        assertFalse(decision.accepted());
        assertEquals(CompletionGate.Rule.TEXTUAL_TOOL_CALL, decision.rule());
        assertTrue(decision.instruction().contains("read_file"));
    }

    @Test
    void fencedJsonToolCallIsAlsoRejected() {
        CompletionGate gate = gate(CompletionGate.Rule.TEXTUAL_TOOL_CALL);
        String content = "```json\n{\"tool\": \"write_file\", \"arguments\": {}}\n```";
        assertFalse(gate.evaluate(facts(content)).accepted());
    }

    /**
     * 关键的假阳性防线：本仓库自己就是个 Agent CLI，正常回答里提到工具名、
     * 甚至贴一段 schema 片段都是家常便饭，不能因此判它没收尾。
     */
    @Test
    void prosementioningToolNameIsNotTreatedAsToolCall() {
        CompletionGate gate = gate(CompletionGate.Rule.TEXTUAL_TOOL_CALL);
        String content = "我用 read_file 读了 pom.xml，它的 schema 里写着 \"name\": \"read_file\"，"
                + "所以这个字段是必填的。";
        assertTrue(gate.evaluate(facts(content)).accepted());
    }

    @Test
    void jsonNamingAnUnregisteredToolIsNotTreatedAsToolCall() {
        CompletionGate gate = gate(CompletionGate.Rule.TEXTUAL_TOOL_CALL);
        assertTrue(gate.evaluate(facts("{\"name\": \"some_other_thing\", \"arguments\": {}}")).accepted());
    }

    // ---------- UNVERIFIED_CLAIM ----------

    @Test
    void claimingFileChangesWithoutMutationToolIsRejected() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        CompletionGate.Decision decision = gate.evaluate(
                facts("已修改 Agent.java，补上了缺失的空指针判断。", "read_file", "grep_code"));
        assertFalse(decision.accepted());
        assertEquals(CompletionGate.Rule.UNVERIFIED_CLAIM, decision.rule());
        assertTrue(decision.instruction().contains("write_file"));
        assertTrue(decision.instruction().contains("read_file"), "应列出实际调用过的工具");
    }

    @Test
    void claimingTestsPassedWithoutExecuteCommandIsRejected() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        CompletionGate.Decision decision = gate.evaluate(facts("改完了，测试通过。", "write_file"));
        assertFalse(decision.accepted());
        assertTrue(decision.instruction().contains("execute_command"));
    }

    @Test
    void claimBackedByActualMutationToolIsAccepted() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        assertTrue(gate.evaluate(facts("已修改 Agent.java。", "write_file")).accepted());
    }

    /** 提议而非声称完成，不该被拦。 */
    @Test
    void proposalWithoutCompletionClaimIsAccepted() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        assertTrue(gate.evaluate(facts("建议把这里改成 Optional，我没有直接动文件。", "read_file")).accepted());
    }

    /** MCP 工具是动态注册的，本地无从判断它会不会改文件，宁可放行也不误杀。 */
    @Test
    void opaqueMcpToolUseSuppressesUnverifiedClaim() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        assertTrue(gate.evaluate(facts("已创建了配置文件。", "mcp__fs__write")).accepted());
    }

    // ---------- SELF_CHECK ----------

    @Test
    void selfCheckIsOffByDefaultAndOnWhenConfigured() {
        String old = System.getProperty(CompletionGate.PROP_SELF_CHECK);
        try {
            System.clearProperty(CompletionGate.PROP_SELF_CHECK);
            assertTrue(CompletionGate.fromSystemProperties()
                    .evaluate(facts("结论是这样的。")).accepted());

            System.setProperty(CompletionGate.PROP_SELF_CHECK, "on");
            CompletionGate.Decision decision = CompletionGate.fromSystemProperties()
                    .evaluate(facts("结论是这样的。"));
            assertFalse(decision.accepted());
            assertEquals(CompletionGate.Rule.SELF_CHECK, decision.rule());
        } finally {
            restore(CompletionGate.PROP_SELF_CHECK, old);
        }
    }

    // ---------- 上限与开关 ----------

    @Test
    void totalInterventionsAreCapped() {
        CompletionGate gate = new CompletionGate(
                EnumSet.allOf(CompletionGate.Rule.class), 2);
        assertFalse(gate.evaluate(facts("")).accepted());
        assertFalse(gate.evaluate(
                facts("{\"name\": \"read_file\", \"arguments\": {}}")).accepted());
        // 第三条规则本来会命中，但总次数已经用满
        assertTrue(gate.evaluate(facts("已修改了文件。", "read_file")).accepted());
        assertEquals(2, gate.totalInterventions());
    }

    @Test
    void disabledGateAlwaysAccepts() {
        CompletionGate gate = CompletionGate.disabled();
        assertFalse(gate.isEnabled());
        assertTrue(gate.evaluate(facts("")).accepted());
    }

    @Test
    void propertySwitchTurnsGateOff() {
        String old = System.getProperty(CompletionGate.PROP_ENABLED);
        try {
            System.setProperty(CompletionGate.PROP_ENABLED, "off");
            CompletionGate gate = CompletionGate.fromSystemProperties();
            assertFalse(gate.isEnabled());
            assertTrue(gate.evaluate(facts("")).accepted());
        } finally {
            restore(CompletionGate.PROP_ENABLED, old);
        }
    }

    @Test
    void readOnlyGateOmitsUnverifiedClaimAndSelfCheck() {
        String old = System.getProperty(CompletionGate.PROP_SELF_CHECK);
        try {
            System.setProperty(CompletionGate.PROP_SELF_CHECK, "on");
            CompletionGate gate = CompletionGate.readOnlyFromSystemProperties();
            assertTrue(gate.evaluate(facts("已修改了文件。", "read_file")).accepted());
            assertTrue(gate.evaluate(facts("这是我的结论。", "read_file")).accepted());
            assertFalse(gate.evaluate(facts("")).accepted());
        } finally {
            restore(CompletionGate.PROP_SELF_CHECK, old);
        }
    }

    @Test
    void decisionAcceptCarriesNoInstruction() {
        CompletionGate.Decision accepted = CompletionGate.Decision.accept();
        assertTrue(accepted.accepted());
        assertNull(accepted.rule());
        assertNull(accepted.instruction());
    }

    @Test
    void factsToleratesNullCollections() {
        CompletionGate.Facts f = CompletionGate.Facts.of("x", null, null);
        assertNotNull(f.invokedToolNames());
        assertTrue(f.invokedToolNames().isEmpty());
        assertTrue(f.availableToolNames().isEmpty());
    }

    private static void restore(String key, String old) {
        if (old == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, old);
        }
    }
}

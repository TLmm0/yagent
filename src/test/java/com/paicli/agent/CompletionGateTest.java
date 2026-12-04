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

    /**
     * 2026-10-12 第三层评测：提示只要求「修正说法」时，模型最后一条回复只剩一段更正说明，
     * 非交互入口把它当最终答案交了出去，前面那份完整回答丢了。
     * 提示里要写明是哪句话触发的，并要求把完整回答重写一遍。
     */
    @Test
    void unverifiedClaimInstructionNamesTriggerAndAsksForTheFullAnswerAgain() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        String instruction = gate.evaluate(facts("已修改 Agent.java，测试通过。", "read_file")).instruction();
        assertTrue(instruction.contains("「已修改」"), instruction);
        assertTrue(instruction.contains("「测试通过」"), instruction);
        assertTrue(instruction.contains("把完整的回答重新写一遍"), instruction);
        assertTrue(instruction.contains("不需要为此去跑命令"), "讲解类回答不该被逼着去跑构建来「证明」：" + instruction);
    }

    /** 2026-10-12 第三层评测里真实误拦的原句：讲解代码时转述收尾提示词，「已验证」只是清单里的一项。 */
    @Test
    void slashEnumeratedStatusWordsAreNotClaims() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        String content = "提醒机会用掉之后再次攒满循环节，才走 finalizePartialResult：禁用工具，"
                + "按 finalizationInstruction() 做一次最佳努力收尾——必须交代已完成/已验证/未完成/下一步，不得声称全部完成。";
        assertTrue(gate.evaluate(facts(content, "grep_code", "read_file")).accepted());
        assertTrue(gate(CompletionGate.Rule.UNVERIFIED_CLAIM)
                .evaluate(facts("汇总里会列出测试通过/失败的数量。", "read_file")).accepted());
    }

    /**
     * 2026-10-19 第三层评测里又被误拦的原句：转述安全阀收尾要求时省掉了「未完成」，清单里只剩「阻塞」不是已完成的状态。
     * 收尾提示词（budget-finalization.md）自己写的就是「未完成或阻塞」。
     */
    @Test
    void statusListWithBlockedItemIsNotAClaim() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        String content = "真正收尾时也不丢弃已做的工作：禁用工具 + 一次「最佳努力收尾」请求，"
                + "要求模型交代已完成/已验证/阻塞/建议下一步（`finalizationInstruction`，`AgentBudget.java:419`）。";
        assertTrue(gate.evaluate(facts(content, "grep_code", "read_file")).accepted());
    }

    /**
     * 带具体日期的完成时是在讲历史：2026-10-19 第三层评测里讲 /plan 来历的原句，
     * 「2026-10-13 已删除」被当成声称删过文件拦了下来。
     */
    @Test
    void datedPastEventsAreHistoryNotClaims() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        String content = "历史上它曾是独立的 Plan-and-Execute（规划器出 DAG 再逐个执行），2026-10-13 已删除——"
                + "规划器调模型时不带工具、没看代码就定计划，而且它是第三条要同步维护的主循环，出现过漂移。";
        assertTrue(gate.evaluate(facts(content, "grep_code", "read_file")).accepted());
        assertTrue(gate(CompletionGate.Rule.UNVERIFIED_CLAIM)
                .evaluate(facts("RAG 那套索引 8 月 31 日已删除，现在全靠实时搜索。", "read_file")).accepted());
    }

    /** 日期只管它所在的分句：前一句带日期，后一句照样是声称。 */
    @Test
    void dateInAnotherClauseDoesNotExcuseAClaim() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        CompletionGate.Decision decision = gate.evaluate(facts(
                "这个类是 2026-10-13 加的。我已删除了它的旧测试。", "read_file"));
        assertFalse(decision.accepted());
        assertTrue(decision.instruction().contains("「已删除」"), decision.instruction());
    }

    /** 斜杠只是写法，没有否定项的并列仍然是声称：改了文件却没跑过任何命令，就不能说测试和编译都过了。 */
    @Test
    void slashJoinedPositiveClaimsAreStillClaims() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        CompletionGate.Decision decision = gate.evaluate(facts("改完了，测试通过/编译通过。", "write_file"));
        assertFalse(decision.accepted());
        assertTrue(decision.instruction().contains("execute_command"));
    }

    /** 引号和代码里的字眼是提到这些词，不是声称做过——解释闸门本身的回答必然会写出它们。 */
    @Test
    void quotedOrCodeFormattedClaimWordsAreMentions() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        assertTrue(gate.evaluate(facts("闸门会拦下声称「已修改 / 测试通过」却没调过写入工具的回答。", "read_file")).accepted());
        assertTrue(gate.evaluate(facts("日志里出现 `构建成功` 只说明打包没报错。", "read_file")).accepted());
    }

    /** 条件分句里的完成时是假设：讲「漏改会怎样」的回答几乎一定这么写。 */
    @Test
    void conditionalClausesAreHypothesesNotClaims() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        assertTrue(gate.evaluate(facts(
                "如果只修改了 CliCommandParser 和 switch，命令能跑，但补全和 slash palette 里看不见它。",
                "grep_code", "read_file")).accepted());
        assertTrue(gate.evaluate(facts("一旦测试通过就可以合并。", "read_file")).accepted());
    }

    /** 跳过的只是提到的那几处，同一段里真正的声称照拦不误。 */
    @Test
    void realClaimIsCaughtEvenNextToMentionsAndConditions() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        CompletionGate.Decision decision = gate.evaluate(facts(
                "闸门会拦「已修改」这种说法。如果你同意，我已修改了配置文件。", "read_file"));
        assertFalse(decision.accepted());
        assertTrue(decision.instruction().contains("「已修改」"), decision.instruction());
    }

    /** 提示以 user 消息注入，不说明来源的话模型会把它当成用户在质疑，最后交出去一段答辩。 */
    @Test
    void everyRejectionSaysItComesFromTheProgramNotTheUser() {
        CompletionGate gate = new CompletionGate(EnumSet.allOf(CompletionGate.Rule.class), 4);
        List<CompletionGate.Decision> rejections = List.of(
                gate.evaluate(facts("")),
                gate.evaluate(facts("{\"name\": \"read_file\", \"arguments\": {}}")),
                gate.evaluate(facts("已修改了文件。", "read_file")),
                gate.evaluate(facts("结论是这样的。", "read_file")));
        for (CompletionGate.Decision decision : rejections) {
            assertFalse(decision.accepted());
            assertTrue(decision.instruction().startsWith(CompletionGate.Decision.ORIGIN_NOTE),
                    decision.rule() + " 的提示没有说明来源");
        }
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

    /** edit_file 是改已有文件的主路径，用它改过再说「已修改」不能被当成没动手。 */
    @Test
    void claimBackedByEditFileIsAccepted() {
        CompletionGate gate = gate(CompletionGate.Rule.UNVERIFIED_CLAIM);
        assertTrue(gate.evaluate(facts("已修改 Agent.java。", "edit_file")).accepted());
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

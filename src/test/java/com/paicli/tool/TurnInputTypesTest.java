package com.paicli.tool;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「工具权限只来自用户亲手提交的原文」这条不变量，以前靠调用方记得传对参数维护，
 * 已经漏过一次（{@code storeExplicitBrowserMemoryHint} 收到过展开后的文本）。
 *
 * <p>现在改由类型系统兜住。这些用例守的是让类型化生效的那几个结构性前提——
 * 它们一旦被"顺手改回 String"就会失效，而那种改动在 code review 里看着人畜无害。</p>
 */
class TurnInputTypesTest {

    /**
     * 三个 Agent 入口的双参重载必须收类型，不能收 String。
     *
     * <p>这是整条不变量的地基：只要签名还是 {@code (String, String)}，
     * 两个相邻的同类型参数就永远可能被传反，而编译器不会说话。</p>
     */
    @Test
    void agentEntryPointsTakeTypedInputsNotStrings() throws Exception {
        for (String className : List.of(
                "com.paicli.agent.Agent",
                "com.paicli.agent.PlanExecuteAgent")) {
            Class<?> type = Class.forName(className);
            List<Method> twoArgRuns = Arrays.stream(type.getDeclaredMethods())
                    .filter(m -> "run".equals(m.getName()) && m.getParameterCount() == 2)
                    .toList();
            assertEquals(1, twoArgRuns.size(),
                    className + " 应恰好有一个双参 run");
            Class<?>[] params = twoArgRuns.get(0).getParameterTypes();
            assertEquals(ExpandedInput.class, params[0],
                    className + " 的投喂内容参数必须是 ExpandedInput");
            assertEquals(SubmittedInput.class, params[1],
                    className + " 的策略输入参数必须是 SubmittedInput");
        }
    }

    /**
     * {@code fromUserInput} 的 String 重载必须保持包私有。
     *
     * <p>它只是为了让本包内几十个测试不必逐个包装。一旦有人把它改成 public，
     * {@code com.paicli.agent} 里的生产代码就又能传任意字符串进来，类型化就白做了。</p>
     */
    @Test
    void stringOverloadStaysPackagePrivateSoProductionCodeCannotReachIt() throws Exception {
        for (Class<?>[] signature : List.of(
                new Class<?>[]{String.class},
                new Class<?>[]{String.class, boolean.class, boolean.class})) {
            Method method = TurnToolPolicy.class.getDeclaredMethod("fromUserInput", signature);
            assertFalse(java.lang.reflect.Modifier.isPublic(method.getModifiers()),
                    "fromUserInput" + Arrays.toString(signature) + " 一旦转 public，生产代码就能绕过类型边界");
        }
        // 类型化的那条必须是 public，否则 agent 包够不到
        assertTrue(java.lang.reflect.Modifier.isPublic(
                        TurnToolPolicy.class.getDeclaredMethod(
                                "fromUserInput", SubmittedInput.class, boolean.class, boolean.class)
                                .getModifiers()),
                "SubmittedInput 重载必须 public");
    }

    /**
     * 没有展开的入口（TUI / 微信 / Runtime API / headless）用 sameAs 明确表达
     * "这里两者本来就相同"，而不是做一次看起来像类型转换的包装。
     */
    @Test
    void sameAsCarriesTheSubmittedTextUnchanged() {
        SubmittedInput submitted = SubmittedInput.of("  读一下 README  ");
        assertEquals(submitted.text(), ExpandedInput.sameAs(submitted).text());
    }

    /**
     * null 归一为空串：策略判定里到处是 contains / matches，让 null 漏进去会变成 NPE，
     * 而 NPE 在这条路径上等于"策略没跑"，比拒绝更危险。
     */
    @Test
    void nullTextNormalizesToEmptyInsteadOfPropagating() {
        assertEquals("", SubmittedInput.of(null).text());
        assertEquals("", ExpandedInput.of(null).text());
        assertTrue(SubmittedInput.of(null).isBlank());
    }
}

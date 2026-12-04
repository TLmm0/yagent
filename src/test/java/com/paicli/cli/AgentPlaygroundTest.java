package com.paicli.cli;

import com.paicli.cli.AgentPlayground.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link AgentPlayground} 的脚本重放入口 —— 手工断点用，不是回归测试。
 *
 * <p><b>想自己一句句敲，请跑 {@link AgentPlayground#main} 而不是本类</b>：
 * IntelliJ 的 JUnit Console 是只读的，打不了字；Application 运行配置的 Console 才能输入。
 * 本类适合把同一组输入反复重放，复现固定的 bug。
 *
 * <p>命令行：
 * <pre>{@code
 * mvn test -Dtest=AgentPlaygroundTest -DskipTests=false -Dpaicli.playground=true
 * mvn test -Dtest=AgentPlaygroundTest -DskipTests=false -Dpaicli.playground=true \
 *          -Dpaicli.playground.prompt="帮我看看 GLMClient 的窗口是怎么算的"
 * }</pre>
 *
 * <p>会真的花钱、会真的联网，所以默认被 {@code paicli.playground} 开关挡着，
 * 忘了加参数时是跳过而不是偷偷跑，{@code -Pquick} 里也排除了本类。
 */
@EnabledIfSystemProperty(named = "paicli.playground", matches = "true")
class AgentPlaygroundTest {

    /** 改这里。多个元素 = 多轮对话，共享同一个 Agent 的历史与记忆。 */
    private static final List<String> PROMPTS = List.of(
            "我叫小王，正在调 yagent 的记忆模块。",
            "我刚才说我叫什么？"
    );

    /**
     * 把 PROMPTS 里写死的几轮按顺序重放，用于复现固定 bug。
     * 想自己一句句敲请跑 AgentPlayground.main —— IntelliJ 的 JUnit Console 是只读的。
     */
    @Test
    void replayConversation() {
        Session session = AgentPlayground.open();
        assumeTrue(session != null, "没有可用的 API Key，先配好 .env 再跑");
        try {
            int turn = 0;
            for (String prompt : prompts()) {
                String answer = AgentPlayground.runTurn(session, ++turn, prompt);
                assertFalse(answer == null || answer.isBlank(),
                        "第 " + turn + " 轮没有拿到回答——主循环或 provider 出问题了");
            }
            AgentPlayground.printMemoryStatus(session);
        } finally {
            session.close();
        }
    }

    /** 允许用 -Dpaicli.playground.prompt=... 临时覆盖，省得为了一句话改代码。 */
    private static List<String> prompts() {
        String override = System.getProperty("paicli.playground.prompt");
        return override == null || override.isBlank() ? PROMPTS : List.of(override.trim());
    }
}

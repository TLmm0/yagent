package com.paicli.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.config.PaiCliConfig;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClientFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 代码检索的**端到端**评测：只给自然语言问题，让模型自己决定搜什么。
 *
 * <p>与 {@link CodeSearchGoldenSetTest} 的分工是本类存在的全部理由。那个测试从
 * {@code golden-set.json} 里读预先填好的 {@code pattern}，锁的是"给定正确关键词，
 * grep→read 这条链路能不能在预算内命中确切行"。它绕过了「从问题推出关键词」这一步——
 * 而那恰恰是 2026-08-31 下线向量检索时，被转交给模型承担的那部分能力。
 * 只跑确定性测试，等于删掉了一个能力却从不度量它的替代品。</p>
 *
 * <p>本类只喂 {@code question}，忽略 {@code pattern} 和 {@code glob}，看模型自己发起的
 * 搜索能不能落到 {@code expectedPath} 上。因此它**必须调真实模型**，也就必然慢、要花钱、
 * 结果不完全确定。所以：</p>
 *
 * <ul>
 *   <li>要显式开 {@code -Dpaicli.eval.codesearch=true} 才会跑，避免全量回归时误触发计费</li>
 *   <li>没有可用 API Key 时跳过而不是失败</li>
 *   <li>不进 {@code -Pquick}，它不是回归测试，是评测</li>
 *   <li>断言是"整体命中率不低于阈值"而不是"每条都必须过"——模型有波动，
 *       逐条硬断言会让这个测试变成噪音源，反而没人看</li>
 * </ul>
 *
 * <p>用法：{@code mvn test -Dtest=CodeSearchEndToEndEvalTest -DskipTests=false
 * -Dpaicli.eval.codesearch=true}</p>
 */
@EnabledIfSystemProperty(named = "paicli.eval.codesearch", matches = "true",
        disabledReason = "端到端评测要调真实模型，需显式开启")
class CodeSearchEndToEndEvalTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 每条问题最多允许模型转几轮搜索，超过就算没找到。用来兜住成本。 */
    private static final int MAX_SEARCH_ROUNDS = 3;

    /** 命中率下限。定在 0.6 是因为 5 条用例里允许错 2 条——低于这个说明模型侧真的退化了。 */
    private static final double MIN_HIT_RATE = 0.6;

    private static final String SEARCH_SYSTEM_PROMPT = """
            你在一个 Java 项目里定位代码。只用 grep_code 和 glob_files 搜索，不要读文件、不要改文件。
            拿到搜索结果后，如果已经能确定目标文件，直接回答该文件的仓库相对路径，不要再调工具。
            如果还不确定，换关键词继续搜，最多再搜两轮。
            """;

    /**
     * 只给自然语言问题，模型自己想关键词，看能不能落到预期文件上。
     *
     * <p>这是删掉 rag 包之后唯一能证明"语义那一步由模型承担了"的证据。</p>
     */
    @Test
    void modelDerivesItsOwnSearchTermsAndLandsOnTheExpectedFile() throws Exception {
        LlmClient llmClient = LlmClientFactory.createFromConfig(PaiCliConfig.load());
        assumeTrue(llmClient != null, "没有可用的 API Key，跳过端到端评测");

        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectRoot.toString());
        List<GoldenCase> cases = loadGoldenSet();

        List<String> misses = new ArrayList<>();
        for (GoldenCase goldenCase : cases) {
            // 刻意只传 question：pattern 和 glob 是给确定性测试用的，这里用了就等于又绕过了要测的那一步
            boolean hit = searchReachesExpectedPath(
                    llmClient, registry, goldenCase.question(), goldenCase.expectedPath());
            if (!hit) {
                misses.add(goldenCase.id());
            }
        }

        int total = cases.size();
        double hitRate = (double) (total - misses.size()) / total;
        assertTrue(hitRate >= MIN_HIT_RATE, () -> String.format(
                "端到端命中率 %.0f%% 低于下限 %.0f%%，未命中用例：%s%n"
                        + "模型没能从自然语言问题推出可用的搜索词——这正是下线向量检索时押注的那部分能力。",
                hitRate * 100, MIN_HIT_RATE * 100, misses));
    }

    /** 让模型自由搜索若干轮，只要任意一轮的搜索结果里出现了预期路径就算命中。 */
    private static boolean searchReachesExpectedPath(LlmClient llmClient,
                                                     ToolRegistry registry,
                                                     String question,
                                                     String expectedPath) throws Exception {
        List<LlmClient.Tool> searchTools = registry.getToolDefinitions().stream()
                .filter(tool -> "grep_code".equals(tool.name()) || "glob_files".equals(tool.name()))
                .toList();

        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system(SEARCH_SYSTEM_PROMPT));
        history.add(LlmClient.Message.user(question));

        for (int round = 0; round < MAX_SEARCH_ROUNDS; round++) {
            LlmClient.ChatResponse response =
                    llmClient.chat(history, searchTools, LlmClient.StreamListener.NO_OP);
            if (!response.hasToolCalls()) {
                // 模型不再搜索了：它给的最终回答里如果直接点了名，也算命中
                return response.content() != null && response.content().contains(expectedPath);
            }
            history.add(LlmClient.Message.assistant(
                    response.reasoningContent(), response.content(), response.toolCalls()));

            for (LlmClient.ToolCall toolCall : response.toolCalls()) {
                String result = registry.executeTool(
                        toolCall.function().name(), toolCall.function().arguments());
                if (result != null && result.contains(expectedPath)) {
                    return true;
                }
                history.add(LlmClient.Message.tool(toolCall.id(), result));
            }
        }
        return false;
    }

    private static List<GoldenCase> loadGoldenSet() throws Exception {
        try (InputStream in = CodeSearchEndToEndEvalTest.class
                .getResourceAsStream("/code-search/golden-set.json")) {
            return MAPPER.readValue(in, new TypeReference<List<GoldenCase>>() {});
        }
    }

    /** 与 golden-set.json 同构；本类只消费 id / question / expectedPath 三个字段。 */
    private record GoldenCase(
            String id,
            String question,
            String pattern,
            String glob,
            String expectedPath,
            String expectedText
    ) {}
}

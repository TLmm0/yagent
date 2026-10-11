package com.paicli.eval.harness;

import com.paicli.config.PaiCliConfig;
import com.paicli.eval.LlmJudge;
import com.paicli.eval.PositionBalancedPairwiseJudge;
import com.paicli.llm.LlmClient;
import com.paicli.llm.LlmClientFactory;

import java.io.IOException;
import java.util.List;

/**
 * 第三层：没有唯一答案的题，交给另一个模型按评分规则判。
 *
 * <p>前两层的判据都是确定性的——编译器、断言、轨迹里有没有某个工具名。
 * 但「解释得清不清楚」「有没有漏掉关键环节」「是不是在一本正经地编」
 * 这些没法写成断言，又恰恰是 agent 最容易悄悄变差的地方。</p>
 *
 * <p><b>裁判必须换一家模型。</b>模型对自己的输出有系统性偏好，让 GLM 判 GLM
 * 相当于自己给自己打分。这个类在裁判和被测模型撞上时直接拒绝运行，
 * 而不是打印一句警告继续跑——一个悄悄失效的裁判比没有裁判更糟，
 * 它会给出一串看起来很专业的分数。</p>
 *
 * <p>配置：{@code -Dpaicli.eval.judge.provider=anthropic -Dpaicli.eval.judge.model=claude-opus-5}。
 * 不配就按「和被测 provider 不同的第一个可用 provider」自动挑。</p>
 */
public final class JudgeHarness {

    /** 加权总分的及格线（0~100）。总分由 Java 算，不交给模型。 */
    private static final double PASS_THRESHOLD = 70.0;

    private final LlmClient judgeClient;
    private final LlmJudge pointwise;
    private final PositionBalancedPairwiseJudge pairwise;

    private JudgeHarness(LlmClient judgeClient) {
        this.judgeClient = judgeClient;
        this.pointwise = new LlmJudge(judgeClient, PASS_THRESHOLD);
        this.pairwise = new PositionBalancedPairwiseJudge(judgeClient);
    }

    /**
     * 建一个裁判。裁判与被测模型同源时返回 null —— 调用方应当跳过而不是降级，
     * 让「没跑」比「跑了但结果没意义」更显眼。
     */
    public static JudgeHarness create(LlmClient subject) {
        LlmClient judge = resolveJudgeClient(subject);
        if (judge == null) {
            return null;
        }
        return new JudgeHarness(judge);
    }

    private static LlmClient resolveJudgeClient(LlmClient subject) {
        PaiCliConfig config = PaiCliConfig.load();
        String wantProvider = System.getProperty("paicli.eval.judge.provider");
        String wantModel = System.getProperty("paicli.eval.judge.model");
        // GLM 有多条计费通道，不显式给 base-url 会被路由到 Coding Plan 端点。
        String wantBaseUrl = System.getProperty("paicli.eval.judge.base.url");

        if (wantProvider != null && !wantProvider.isBlank()) {
            LlmClient explicit = wantModel == null || wantModel.isBlank()
                    ? LlmClientFactory.create(wantProvider, config)
                    : LlmClientFactory.createExplicit(wantProvider, wantModel, wantBaseUrl, config);
            return sameAsSubject(explicit, subject) ? null : explicit;
        }

        // 没显式配就挑第一个和被测 provider 不同、且有 Key 的。
        for (String provider : new String[]{"anthropic", "deepseek", "glm", "kimi", "step"}) {
            if (subject != null && provider.equalsIgnoreCase(subject.getProviderName())) {
                continue;
            }
            LlmClient candidate = LlmClientFactory.create(provider, config);
            if (candidate != null && !sameAsSubject(candidate, subject)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean sameAsSubject(LlmClient judge, LlmClient subject) {
        if (judge == null) {
            return true;
        }
        if (subject == null) {
            return false;
        }
        return isSelfJudging(judge.getProviderName(), judge.getModelName(),
                subject.getProviderName(), subject.getModelName());
    }

    /**
     * 裁判和被测是不是同一个模型。提成纯函数是为了能被免费测到——
     * 这条判断一旦失效，整个第三层会安静地退化成「自己给自己打分」，
     * 而输出看起来和正常运行一模一样。
     */
    public static boolean isSelfJudging(String judgeProvider, String judgeModel,
                                        String subjectProvider, String subjectModel) {
        return judgeProvider != null && subjectProvider != null
                && judgeProvider.equalsIgnoreCase(subjectProvider)
                && judgeModel != null && subjectModel != null
                && judgeModel.equalsIgnoreCase(subjectModel);
    }

    /** 裁判用的客户端。给需要自定义判法的评测用，比如逐条核对摘要里的事实。 */
    public LlmClient client() {
        return judgeClient;
    }

    public String providerName() {
        return judgeClient.getProviderName();
    }

    public String modelName() {
        return judgeClient.getModelName();
    }

    // ------------------------------------------------------------- pointwise

    /**
     * 按评分规则给一个答案打分。用于「绝对质量下限」：有没有硬性违规、够不够及格。
     *
     * <p>不需要基线就能跑，所以第一次跑就有结论。缺点是绝对分数在不同批次之间会漂移，
     * 所以它只用来卡下限，不用来看趋势——看趋势是 {@link #comparePair} 的活。</p>
     */
    public LlmJudge.EvaluationResult score(String caseId, String userInput, String constraints,
                                           String answer, Trajectory trajectory,
                                           List<LlmJudge.Rubric> rubrics) throws IOException {
        return pointwise.evaluate(
                new LlmJudge.EvaluationCase(caseId, userInput, constraints, answer,
                        TrajectoryDigest.render(trajectory)),
                rubrics);
    }

    // -------------------------------------------------------------- pairwise

    /**
     * 和基线答案两两对比，位置交换两次，两次同向才算赢。
     *
     * <p>这是第三层里更可信的那一半：绝对分数会漂，但「这次比上次好还是差」
     * 稳得多。裁判有位置偏好（系统性偏向某个位置上的候选），交换位置跑两次、
     * 只接受两次一致的结论，就是在扣掉这个偏好。不一致时判平，
     * 宁可说不出结论，也不要给一个由位置决定的结论。</p>
     */
    public PositionBalancedPairwiseJudge.PairwiseResult comparePair(
            String userInput, String constraints,
            String baselineAnswer, String candidateAnswer, String rubric) throws IOException {
        return pairwise.compare(userInput, constraints, baselineAnswer, candidateAnswer, rubric);
    }
}

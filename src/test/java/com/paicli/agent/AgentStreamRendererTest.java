package com.paicli.agent;

import com.paicli.llm.LlmClient;
import com.paicli.hitl.ApprovalRequest;
import com.paicli.hitl.ApprovalResult;
import com.paicli.render.Renderer;
import com.paicli.render.StatusInfo;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentStreamRendererTest {

    /**
     * 还没有完整行可输出时，不提前打印空的思考标题。
     */
    @Test
    void shouldNotPrintEmptyReasoningHeadingBeforeTextIsFlushable() throws Exception {
        LlmClient.StreamListener renderer = newStreamRenderer();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));

            renderer.onReasoningDelta("继续查看 src 目录下的包结构");
            String afterDelta = output.toString(StandardCharsets.UTF_8);
            assertFalse(afterDelta.contains("思考过程"),
                    "没有完整行时不应先打印空的思考标题: " + afterDelta);

            invokeNoArg(renderer, "resetBetweenIterations");
        } finally {
            System.setOut(originalOut);
        }

        String rendered = output.toString(StandardCharsets.UTF_8);
        assertTrue(rendered.contains("思考过程"));
        assertTrue(rendered.contains("继续查看 src 目录下的包结构"));
    }

    /**
     * 纯空白的推理内容不产生标题。
     */
    @Test
    void shouldIgnoreWhitespaceOnlyReasoningAcrossIterationReset() throws Exception {
        LlmClient.StreamListener renderer = newStreamRenderer();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
            renderer.onReasoningDelta("  \n");
            invokeNoArg(renderer, "resetBetweenIterations");
        } finally {
            System.setOut(originalOut);
        }

        String rendered = output.toString(StandardCharsets.UTF_8);
        assertFalse(rendered.contains("思考过程"),
                "空白 reasoning 不应打印空的思考标题: " + rendered);
    }

    /**
     * 跨多轮工具调用时思考标题只打印一次。
     * 每轮都打一遍会把对话流冲成一堆重复标题。
     */
    @Test
    void shouldPrintReasoningHeadingOnlyOnceAcrossToolIterations() throws Exception {
        LlmClient.StreamListener renderer = newStreamRenderer();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
            renderer.onReasoningDelta("我先查找 ROADMAP.md。\n");
            invokeNoArg(renderer, "resetBetweenIterations");
            renderer.onReasoningDelta("已经读到内容，接下来总结给用户。\n");
            invokeNoArg(renderer, "finish");
        } finally {
            System.setOut(originalOut);
        }

        String rendered = output.toString(StandardCharsets.UTF_8);
        assertTrue(rendered.contains("我先查找 ROADMAP.md。"));
        assertTrue(rendered.contains("已经读到内容，接下来总结给用户。"));
        assertTrue(rendered.contains("思考过程"));
        assertTrue(countOccurrences(rendered, "思考过程") == 1,
                "同一次 ReAct 运行中工具调用前后的 reasoning 应归到同一个思考区: " + rendered);
    }

    /**
     * 有 inline thinking 面板时推理走面板，不再往 transcript 打标题。
     */
    @Test
    void inlineThinkingPanelReceivesReasoningInsteadOfTranscriptHeading() throws Exception {
        ThinkingRenderer thinkingRenderer = new ThinkingRenderer();
        LlmClient.StreamListener renderer = newStreamRenderer(thinkingRenderer);

        invokeNoArg(renderer, "beginThinking");
        renderer.onReasoningDelta("我先判断用户意图。\n");
        renderer.onContentDelta("好的");
        invokeNoArg(renderer, "finish");

        String transcript = thinkingRenderer.transcript();
        assertTrue(thinkingRenderer.started);
        assertTrue(thinkingRenderer.ended);
        assertTrue(thinkingRenderer.thinking().contains("我先判断用户意图。"));
        assertFalse(transcript.contains("思考过程"), transcript);
        assertFalse(transcript.contains("Thinking..."),
                "inline thinking 面板收起后不应再把整段思考刷进正文流: " + transcript);
        assertFalse(transcript.contains("│ 我先判断用户意图。"),
                "inline thinking 面板收起后不应在正文流残留推理行: " + transcript);
        assertFalse(transcript.contains("π 回复"), transcript);
        assertTrue(transcript.contains("好的"), transcript);
    }

    private LlmClient.StreamListener newStreamRenderer() throws Exception {
        Class<?> rendererClass = Class.forName("com.paicli.agent.Agent$StreamRenderer");
        Constructor<?> constructor = rendererClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        return (LlmClient.StreamListener) constructor.newInstance();
    }

    private LlmClient.StreamListener newStreamRenderer(Renderer renderer) throws Exception {
        Class<?> rendererClass = Class.forName("com.paicli.agent.Agent$StreamRenderer");
        Constructor<?> constructor = rendererClass.getDeclaredConstructor(Renderer.class);
        constructor.setAccessible(true);
        return (LlmClient.StreamListener) constructor.newInstance(renderer);
    }

    private void invokeNoArg(Object target, String methodName) throws Exception {
        Method method = target.getClass().getDeclaredMethod(methodName);
        method.setAccessible(true);
        method.invoke(target);
    }

    private int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static final class ThinkingRenderer implements Renderer {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final StringBuilder thinking = new StringBuilder();
        private final PrintStream stream = new PrintStream(output, true, StandardCharsets.UTF_8);
        private boolean started;
        private boolean ended;

        @Override
        public void start() {
        }

        @Override
        public boolean supportsThinkingPanel() {
            return true;
        }

        @Override
        public void beginThinking(String label) {
            started = true;
        }

        @Override
        public void appendThinking(String delta) {
            thinking.append(delta);
        }

        @Override
        public void endThinking() {
            ended = true;
        }

        @Override
        public PrintStream stream() {
            return stream;
        }

        @Override
        public void appendToolCalls(List<LlmClient.ToolCall> toolCalls) {
        }

        @Override
        public void appendDiff(String filePath, String before, String after) {
        }

        @Override
        public void updateStatus(StatusInfo status) {
        }

        @Override
        public ApprovalResult promptApproval(ApprovalRequest request) {
            return ApprovalResult.reject("test");
        }

        @Override
        public int openPalette(String title, List<String> items) {
            return -1;
        }

        @Override
        public void close() {
            stream.close();
        }

        private String transcript() {
            return output.toString(StandardCharsets.UTF_8);
        }

        private String thinking() {
            return thinking.toString();
        }
    }

    /**
     * 有思考过程时，思考和最终结论之间要有一条分界线。
     *
     * <p>分界线打在 onContentDelta 里三条分支汇合之后那一个点上（thinking 面板 /
     * 流式 reasoning / 迟到的 pendingReasoning 都会落到那里），所以只画一次。</p>
     */
    @Test
    void drawsDividerBetweenReasoningAndAnswer() throws Exception {
        LlmClient.StreamListener renderer = newStreamRenderer();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
            renderer.onReasoningDelta("先看一下工具注册表\n");
            // TerminalMarkdownRenderer 按换行 flush，不带换行的内容不会落到流上
            renderer.onContentDelta("结论是这样的");
            renderer.onContentDelta("，继续补充\n");
        } finally {
            System.setOut(originalOut);
        }

        String rendered = output.toString(StandardCharsets.UTF_8);
        assertTrue(rendered.contains("\u2500\u2500\u2500"), "思考和结论之间应有分界线: " + rendered);
        int divider = rendered.indexOf("\u2500\u2500\u2500");
        int answer = rendered.indexOf("结论是这样的");
        assertTrue(divider < answer, "分界线要在结论之前: " + rendered);
        assertTrue(rendered.indexOf("先看一下工具注册表") < divider, "分界线要在思考之后: " + rendered);

        long count = rendered.lines().filter(l -> l.contains("\u2500\u2500\u2500")).count();
        assertTrue(count == 1, "分界线只能画一次，实际 " + count + " 次: " + rendered);
    }

    /**
     * 没有思考过程时不画线——上面什么都没有，再来一条横线只是噪音。
     */
    @Test
    void noDividerWhenThereWasNoReasoning() throws Exception {
        LlmClient.StreamListener renderer = newStreamRenderer();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
            renderer.onContentDelta("直接给结论\n");
        } finally {
            System.setOut(originalOut);
        }

        String rendered = output.toString(StandardCharsets.UTF_8);
        assertFalse(rendered.contains("\u2500\u2500\u2500"), "没有思考就不该有分界线: " + rendered);
    }
}

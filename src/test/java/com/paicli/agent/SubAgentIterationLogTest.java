package com.paicli.agent;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.paicli.llm.GLMClient;
import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 子 Agent 的输出流默认是 {@code OutputStream.nullOutputStream()}（见 {@code ReadOnlyExplorer.SILENT}）。
 * 交互式路径会通过 {@code setOutputSupplier} 换成 {@code Renderer.stream()}，但非交互入口
 * （微信 / Runtime API / headless / 测试）仍然静默，**那里日志是唯一能拿到轮次分布的地方**，而这个分布正是定
 * {@code ReadOnlyExplorer.MAX_ITERATIONS} 的依据——现在那个 12 是拍脑袋定的，没有数据支撑。
 *
 * <p>所以这条日志是交付物本身，不是调试辅助。它被「顺手清理」掉在 code review 里看着人畜无害，
 * 但数据源就断了，这里用断言把它钉住。</p>
 */
class SubAgentIterationLogTest {

    private ListAppender<ILoggingEvent> appender;
    private Logger subAgentLogger;

    @BeforeEach
    void captureSubAgentLog() {
        subAgentLogger = (Logger) LoggerFactory.getLogger(SubAgent.class);
        appender = new ListAppender<>();
        appender.start();
        subAgentLogger.addAppender(appender);
        subAgentLogger.setLevel(Level.INFO);
    }

    @AfterEach
    void detachAppender() {
        subAgentLogger.detachAppender(appender);
        appender.stop();
    }

    /**
     * 转了两轮（一轮工具调用 + 一轮收敛）的任务，日志里的 iterations 必须是 2。
     *
     * <p>格式上与 Agent 的 "ReAct 运行结束（run finished）" 对齐：两条都含 {@code run finished} 与
     * {@code iterations=}，可以用同一条 grep 统计两条路径的轮次分布。</p>
     */
    @Test
    void logsIterationCountOnSuccessfulReturn(@TempDir Path tempDir) {
        ScriptedClient llm = new ScriptedClient(List.of(
                new LlmClient.ChatResponse("assistant", "",
                        List.of(new LlmClient.ToolCall("call_1",
                                "list_dir", "{\"path\":\".\"}")),
                        10, 2),
                new LlmClient.ChatResponse("assistant", "目录里只有构建产物。", null, 20, 8)));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        SubAgent explorer = new SubAgent("explorer-1", AgentRole.EXPLORER, llm, registry);
        explorer.setAllowedTools(ReadOnlyExplorer.READ_ONLY_TOOLS);

        explorer.execute(AgentMessage.task("main", "看看这个目录里有什么"), silent());

        String line = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("run finished"))
                .findFirst()
                .orElse("");

        assertTrue(line.contains("iterations=2"),
                "成功返回时必须记录真实轮次，实际日志：" + line);
        assertTrue(line.contains("name=explorer-1") && line.contains("role=EXPLORER"),
                "要能区分是哪个子 Agent，实际日志：" + line);
        assertTrue(line.contains("inputTokens=") && line.contains("cachedInputTokens="),
                "token 三档要和轮次在同一行，否则统计时对不上账：" + line);
    }

    /**
     * 与主 Agent 的收尾日志共用一条 grep：两条都含 {@code run finished} 和 {@code iterations=}。
     * 格式一旦分叉，统计脚本就得写两套。
     */
    @Test
    void logFormatStaysGreppableAlongsideTheMainAgentLine() {
        ScriptedClient llm = new ScriptedClient(List.of(
                new LlmClient.ChatResponse("assistant", "查完了。", null, 10, 5)));
        SubAgent explorer = new SubAgent("explorer-9", AgentRole.EXPLORER, llm, new ToolRegistry());

        explorer.execute(AgentMessage.task("main", "随便查点什么"), silent());

        List<String> finished = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("run finished"))
                .toList();

        assertEquals(1, finished.size(), "一次 run 只应产生一条收尾日志");
        assertTrue(finished.get(0).matches(".*\\biterations=\\d+.*"),
                "iterations 必须是可直接解析的数字：" + finished.get(0));
    }

    private static PrintStream silent() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }

    private static final class ScriptedClient extends GLMClient {
        private final Queue<ChatResponse> responses;

        private ScriptedClient(List<ChatResponse> responses) {
            super("test-key");
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
        }
    }
}

package com.paicli.render.inline;

import com.paicli.hitl.ApprovalRequest;
import com.paicli.hitl.ApprovalResult;
import org.jline.terminal.Terminal;
import org.jline.utils.NonBlockingReader;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InlineApprovalPrompterTest {

    /**
     * 单键 y 批准（raw 模式下不需要回车）。
     */
    @Test
    void singleCharYReturnsApprove() throws Exception {
        Terminal terminal = mockTerminalReturning('y');
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineApprovalPrompter p = new InlineApprovalPrompter(
                new PrintStream(sink, true, StandardCharsets.UTF_8),
                terminal,
                new BufferedReader(new StringReader("")));
        ApprovalResult result = p.prompt(ApprovalRequest.of("write_file", "{\"path\":\"a\"}", "test"));
        assertEquals(ApprovalResult.Decision.APPROVED, result.decision());
    }

    /**
     * 单键 s 跳过。
     */
    @Test
    void singleCharSReturnsSkip() throws Exception {
        Terminal terminal = mockTerminalReturning('s');
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineApprovalPrompter p = new InlineApprovalPrompter(
                new PrintStream(sink, true, StandardCharsets.UTF_8),
                terminal,
                new BufferedReader(new StringReader("")));
        ApprovalResult result = p.prompt(ApprovalRequest.of("write_file", "{}", "test"));
        assertEquals(ApprovalResult.Decision.SKIPPED, result.decision());
    }

    /**
     * 单键 n 后续输入理由，返回拒绝。
     */
    @Test
    void singleCharNFollowedByReasonReturnsRejected() throws Exception {
        Terminal terminal = mockTerminalReturning('n');
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineApprovalPrompter p = new InlineApprovalPrompter(
                new PrintStream(sink, true, StandardCharsets.UTF_8),
                terminal,
                new BufferedReader(new StringReader("too risky\n")));
        ApprovalResult result = p.prompt(ApprovalRequest.of("write_file", "{}", "test"));
        assertEquals(ApprovalResult.Decision.REJECTED, result.decision());
        assertEquals("too risky", result.reason());
    }

    /**
     * 内置工具按 a 是工具级全部放行。
     */
    @Test
    void singleCharAOnBuiltinToolApproveAll() throws Exception {
        Terminal terminal = mockTerminalReturning('a');
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineApprovalPrompter p = new InlineApprovalPrompter(
                new PrintStream(sink, true, StandardCharsets.UTF_8),
                terminal,
                new BufferedReader(new StringReader("")));
        ApprovalResult result = p.prompt(ApprovalRequest.of("write_file", "{}", "test"));
        assertEquals(ApprovalResult.Decision.APPROVED_ALL, result.decision());
    }

    /**
     * MCP 工具按 a 是 server 级全部放行。
     */
    @Test
    void singleCharAOnMcpToolApproveAllByServer() throws Exception {
        Terminal terminal = mockTerminalReturning('a');
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineApprovalPrompter p = new InlineApprovalPrompter(
                new PrintStream(sink, true, StandardCharsets.UTF_8),
                terminal,
                new BufferedReader(new StringReader("server\n")));
        ApprovalResult result = p.prompt(ApprovalRequest.of("mcp__chrome-devtools__click", "{}", "test"));
        assertEquals(ApprovalResult.Decision.APPROVED_ALL_BY_SERVER, result.decision());
    }

    /**
     * 按 m 并输入合法 JSON 返回修改决定。
     */
    @Test
    void singleCharMWithValidJsonReturnsModified() throws Exception {
        Terminal terminal = mockTerminalReturning('m');
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineApprovalPrompter p = new InlineApprovalPrompter(
                new PrintStream(sink, true, StandardCharsets.UTF_8),
                terminal,
                new BufferedReader(new StringReader("{\"path\":\"safe.txt\"}\n")));
        ApprovalResult result = p.prompt(ApprovalRequest.of("write_file", "{\"path\":\"a\"}", "test"));
        assertEquals(ApprovalResult.Decision.MODIFIED, result.decision());
        assertTrue(result.modifiedArguments().contains("safe.txt"));
    }

    /**
     * raw 模式不可用时回退为拒绝。
     * 读不到按键就不能放行 —— 审批的默认值必须是不通过。
     */
    @Test
    void rawModeFailureFallsThroughToReject() throws Exception {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.enterRawMode()).thenThrow(new RuntimeException("no tty"));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        InlineApprovalPrompter p = new InlineApprovalPrompter(
                new PrintStream(sink, true, StandardCharsets.UTF_8),
                terminal,
                new BufferedReader(new StringReader("")));
        ApprovalResult result = p.prompt(ApprovalRequest.of("write_file", "{}", "test"));
        assertNotNull(result);
        assertEquals(ApprovalResult.Decision.REJECTED, result.decision());
    }

    private static Terminal mockTerminalReturning(char ch) throws Exception {
        Terminal terminal = Mockito.mock(Terminal.class);
        Mockito.when(terminal.enterRawMode()).thenReturn(null);
        NonBlockingReader reader = Mockito.mock(NonBlockingReader.class);
        Mockito.when(reader.read()).thenReturn((int) ch);
        Mockito.when(terminal.reader()).thenReturn(reader);
        return terminal;
    }
}

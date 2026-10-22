package com.paicli.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.llm.LlmClient;
import com.paicli.tool.ToolOutput;
import com.paicli.mcp.protocol.McpToolDescriptor;
import com.paicli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 ToolRegistry 的 MCP 工具注册 / 反注册 / 调用路由。
 *
 * MCP 工具在 ToolRegistry 内部由 {@code mcpTools} 子表持有，executeTool 检测到 mcp__ 前缀后
 * 会路由到注册时提供的 invoker 函数，绕过 Map<String,String> 这个旧入口。
 */
class McpToolRegistrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 注册 MCP 工具并把调用路由到对应 invoker。
     */
    @Test
    void registersAndRoutesMcpToolToInvoker(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            McpToolDescriptor descriptor = sampleDescriptor();
            registry.registerMcpTool(descriptor, args -> "echo:" + args);

            assertTrue(registry.hasTool("mcp__demo__echo"));
            assertTrue(registry.getToolDefinitions().stream().anyMatch(t -> t.name().equals("mcp__demo__echo")));
            assertEquals("echo:{\"text\":\"hi\"}", registry.executeTool("mcp__demo__echo", "{\"text\":\"hi\"}"));
        });
    }

    /**
     * 工具定义按名字排序输出，与注册先后无关。
     * 工具定义排在提示词缓存前缀最前面，顺序漂移会让每轮缓存整段失效。
     */
    @Test
    void toolDefinitionsAreSortedByName(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            registry.registerMcpTool(sampleDescriptor("zeta", "last"), args -> "");
            registry.registerMcpTool(sampleDescriptor("alpha", "first"), args -> "");

            List<String> names = registry.getToolDefinitions().stream().map(LlmClient.Tool::name).toList();
            assertEquals(names.stream().sorted().toList(), names);
            assertEquals(names, registry.getToolDefinitions().stream().map(LlmClient.Tool::name).toList());
        });
    }

    /**
     * 结构化 MCP 输出经过批量执行后不丢失。
     * 批量执行会重新包装结果，图片等结构化内容容易在这一步被压成纯文本。
     */
    @Test
    void structuredMcpOutputSurvivesBatchExecution(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            registry.registerMcpToolOutput(sampleDescriptor(), args -> new ToolOutput(
                    "screenshot",
                    List.of(LlmClient.ContentPart.imageBase64("aGVsbG8=", "image/png"))));

            List<ToolRegistry.ToolExecutionResult> results = registry.executeTools(List.of(
                    new ToolRegistry.ToolInvocation("call-1", "mcp__demo__echo", "{}")));

            assertEquals("screenshot", results.get(0).result());
            assertTrue(results.get(0).hasImageParts());
            assertEquals("image/png", results.get(0).imageParts().get(0).mimeType());
        });
    }

    /**
     * 注销要从工具表和定义列表两处都移除。
     * 只删一处会导致模型看得见但调不动。
     */
    @Test
    void unregisterRemovesMcpToolFromBothViews(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            McpToolDescriptor descriptor = sampleDescriptor();
            registry.registerMcpTool(descriptor, args -> "echo:" + args);
            registry.unregisterMcpTool("mcp__demo__echo");

            assertFalse(registry.hasTool("mcp__demo__echo"));
            assertTrue(registry.getToolDefinitions().stream().noneMatch(t -> t.name().equals("mcp__demo__echo")));
        });
    }

    /**
     * invoker 抛异常时报告为工具错误，registry 不崩。
     */
    @Test
    void invokerExceptionsAreReportedAsToolErrorWithoutCrashingRegistry(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            registry.registerMcpTool(sampleDescriptor(), args -> {
                throw new RuntimeException("upstream broke");
            });

            String result = registry.executeTool("mcp__demo__echo", "{}");
            assertTrue(result.contains("upstream broke"), "结果应包含 invoker 抛出的错误信息: " + result);
        });
    }

    /**
     * 注册时的 null 参数被拒绝。
     */
    @Test
    void registerMcpToolRejectsNullArgs(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            assertThrows(NullPointerException.class,
                    () -> registry.registerMcpTool(null, args -> "x"));
            assertThrows(NullPointerException.class,
                    () -> registry.registerMcpTool(sampleDescriptor(), null));
        });
    }

    /**
     * 按 server 替换工具集是原子的，且只影响该 server。
     * 重启单个 server 不能波及其它 server 的工具。
     */
    @Test
    void replaceMcpToolsForServerAtomicallyReplacesOnlyThatServer(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            registry.registerMcpTool(sampleDescriptor("demo", "old"), args -> "old");
            registry.registerMcpTool(sampleDescriptor("other", "keep"), args -> "keep");

            registry.replaceMcpToolsForServer("demo",
                    List.of(sampleDescriptor("demo", "new")),
                    descriptor -> args -> "new:" + descriptor.name());

            assertFalse(registry.hasTool("mcp__demo__old"));
            assertTrue(registry.hasTool("mcp__demo__new"));
            assertTrue(registry.hasTool("mcp__other__keep"));
            assertEquals("new:new", registry.executeTool("mcp__demo__new", "{}"));
        });
    }

    private static McpToolDescriptor sampleDescriptor() throws Exception {
        return sampleDescriptor("demo", "echo");
    }

    private static McpToolDescriptor sampleDescriptor(String server, String name) throws Exception {
        return new McpToolDescriptor(
                server,
                name,
                "mcp__" + server + "__" + name,
                "Echo input",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}")
        );
    }

    private static void withAuditDir(Path tempDir, ThrowingRunnable body) throws Exception {
        String previous = System.getProperty("paicli.audit.dir");
        System.setProperty("paicli.audit.dir", tempDir.resolve("audit").toString());
        try {
            body.run();
        } finally {
            if (previous == null) {
                System.clearProperty("paicli.audit.dir");
            } else {
                System.setProperty("paicli.audit.dir", previous);
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}

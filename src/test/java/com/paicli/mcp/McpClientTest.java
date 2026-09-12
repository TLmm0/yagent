package com.paicli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.mcp.protocol.McpProtocol;
import com.paicli.mcp.protocol.McpToolDescriptor;
import com.paicli.mcp.resources.McpResourceContent;
import com.paicli.mcp.resources.McpResourceDescriptor;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class McpClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 对 legacy server：先发 server/discover 探测，被拒后回落握手，并补发 initialized 通知。
     * 少发这条通知，不少 server 会一直不进入就绪态。
     */
    @Test
    void initializeProbesDiscoverThenFallsBackToLegacyHandshake() throws Exception {
        // 不注册 server/discover：InMemoryTransport 会回 -32601，等价于老 server 不认识这个方法
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", params -> MAPPER.createObjectNode());
        McpClient client = new McpClient("demo", transport);

        client.initialize();

        List<JsonNode> sent = transport.sentMessages();
        assertEquals(3, sent.size(), "探测 + 握手请求 + initialized 通知");
        assertEquals("server/discover", sent.get(0).path("method").asText());
        assertEquals("initialize", sent.get(1).path("method").asText());
        assertTrue(sent.get(1).has("id"), "初始化请求必须有 id");
        assertEquals("notifications/initialized", sent.get(2).path("method").asText());
        assertFalse(sent.get(2).has("id"), "initialized 是 notification，不应有 id");
        assertEquals(McpProtocol.Era.LEGACY, client.era());
        assertEquals(McpProtocol.LEGACY_VERSION, client.protocolVersion());
        client.close();
    }

    /**
     * 对 modern server：discover 谈成版本后<b>不再发 initialize</b>，
     * 且此后每个请求的 params 都要带上 _meta（协议版本 + 客户端身份）。
     * 漏带 _meta 的方法会被 modern server 单独拒掉，是只在运行时才暴露的错误。
     */
    @Test
    void modernServerSkipsHandshakeAndStampsMetaOnEveryRequest() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("server/discover", params -> readJson("""
                        {"resultType":"complete",
                         "supportedVersions":["2026-07-28"],
                         "capabilities":{"tools":{},"resources":{}},
                         "instructions":"use me wisely"}
                        """))
                .handle("tools/list", p -> readJson("""
                        {"tools":[{"name":"echo","inputSchema":{"type":"object"}}]}
                        """));
        McpClient client = new McpClient("demo", transport);

        client.initialize();
        client.listTools();

        List<JsonNode> sent = transport.sentMessages();
        assertEquals(2, sent.size(), "modern 不发 initialize，也没有 initialized 通知");
        assertEquals("server/discover", sent.get(0).path("method").asText());
        assertEquals("tools/list", sent.get(1).path("method").asText());

        JsonNode meta = sent.get(1).path("params").path("_meta");
        assertEquals(McpProtocol.MODERN_VERSION,
                meta.path("io.modelcontextprotocol/protocolVersion").asText(),
                "业务请求必须声明协议版本");
        assertEquals("paicli",
                meta.path("io.modelcontextprotocol/clientInfo").path("name").asText());

        assertEquals(McpProtocol.Era.MODERN, client.era());
        assertTrue(client.supportsResources(), "capabilities 应取自 DiscoverResult");
        assertEquals("use me wisely", client.serverInstructions());
        client.close();
    }

    /**
     * 收到 -32022 说明对面认得新错误码，是 modern server 只是版本没谈拢——
     * 这时要从 data.supported 里挑版本继续走 modern，而不是回落 legacy。
     */
    @Test
    void unsupportedVersionErrorStaysModernWhenAVersionIsShared() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handleError("server/discover",
                        McpProtocol.ERROR_UNSUPPORTED_PROTOCOL_VERSION,
                        "Unsupported protocol version",
                        readJson("{\"supported\":[\"2026-07-28\",\"2099-01-01\"]}"))
                .handle("tools/list", p -> readJson("{\"tools\":[]}"));
        McpClient client = new McpClient("demo", transport);

        client.initialize();
        client.listTools();

        List<JsonNode> sent = transport.sentMessages();
        assertFalse(sent.stream().anyMatch(m -> "initialize".equals(m.path("method").asText())),
                "-32022 不是老 server 的信号，不该回落握手");
        assertEquals(McpProtocol.Era.MODERN, client.era());
        assertEquals(McpProtocol.MODERN_VERSION, client.protocolVersion());
        client.close();
    }

    /**
     * 同样是 -32022，但没有任何共同版本时只能回落 legacy——那是唯一还可能连上的路径。
     */
    @Test
    void unsupportedVersionErrorWithoutSharedVersionFallsBackToLegacy() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handleError("server/discover",
                        McpProtocol.ERROR_UNSUPPORTED_PROTOCOL_VERSION,
                        "Unsupported protocol version",
                        readJson("{\"supported\":[\"2099-01-01\"]}"))
                .handle("initialize", p -> MAPPER.createObjectNode());
        McpClient client = new McpClient("demo", transport);

        client.initialize();

        assertEquals(McpProtocol.Era.LEGACY, client.era());
        assertTrue(transport.sentMessages().stream()
                        .anyMatch(m -> "initialize".equals(m.path("method").asText())),
                "没有共同版本时应回落握手");
        client.close();
    }

    /**
     * server 的工具列表转换成带 mcp__{server}__{tool} 命名空间的描述符。
     * 加前缀是为了和内置工具区分，也是审批策略识别 MCP 的依据。
     */
    @Test
    void listToolsConvertsServerToolsToNamespacedDescriptors() throws Exception {
        String toolsResponseJson = """
                {
                  "tools": [
                    {"name": "echo", "description": "echo back",
                     "inputSchema": {"type":"object","properties":{"text":{"type":"string"}}}},
                    {"name": "ping",
                     "inputSchema": {"type":"object"}}
                  ]
                }
                """;
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode())
                .handle("tools/list", p -> readJson(toolsResponseJson));
        McpClient client = new McpClient("filesystem", transport);
        client.initialize();

        List<McpToolDescriptor> tools = client.listTools();
        assertEquals(2, tools.size());
        assertEquals("echo", tools.get(0).name());
        assertEquals("filesystem", tools.get(0).serverName());
        assertEquals("mcp__filesystem__echo", tools.get(0).namespacedName());
        assertEquals("echo back", tools.get(0).description());
        assertEquals("object", tools.get(0).inputSchema().path("type").asText());
        client.close();
    }

    /**
     * 工具 schema 里的 $ref 和 anyOf 要被清洗掉。
     * 很多模型不接受这类复合 schema，不清洗会导致整个请求 400。
     */
    @Test
    void listToolsSanitizesSchemaRefAndAnyOf() throws Exception {
        String toolsResponseJson = """
                {
                  "tools": [
                    {"name": "weird",
                     "inputSchema": {
                       "$schema": "http://json-schema.org/draft-07/schema#",
                       "$ref": "#/defs/foo",
                       "type": "object",
                       "anyOf": [
                         {"type": "string"},
                         {"type": "number"}
                       ]
                     }}
                  ]
                }
                """;
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode())
                .handle("tools/list", p -> readJson(toolsResponseJson));
        McpClient client = new McpClient("svc", transport);
        client.initialize();

        List<McpToolDescriptor> tools = client.listTools();
        JsonNode schema = tools.get(0).inputSchema();

        assertFalse(schema.has("$schema"), "$schema 应被删除");
        assertFalse(schema.has("$ref"), "$ref 应被删除");
        assertFalse(schema.has("anyOf"), "anyOf 应被降级，移出顶层");
        assertEquals("object", schema.path("type").asText());
        // anyOf 信息应该融到 description 里
        String desc = schema.path("description").asText("");
        assertTrue(desc.contains("anyOf"), "降级后应在 description 里说明 anyOf 备选: " + desc);
        client.close();
    }

    /**
     * 调用返回的文本内容被格式化后交给模型。
     */
    @Test
    void callToolReturnsFormattedTextContent() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode())
                .handle("tools/call", p -> readJson("""
                        {"content": [
                            {"type": "text", "text": "result line 1"},
                            {"type": "text", "text": "result line 2"}
                        ], "isError": false}
                        """));
        McpClient client = new McpClient("demo", transport);
        client.initialize();

        String result = client.callTool("echo", "{\"text\":\"hi\"}");
        assertTrue(result.contains("result line 1"));
        assertTrue(result.contains("result line 2"));
        assertFalse(result.startsWith("MCP 工具返回错误"));
        client.close();
    }

    /**
     * 调用结果里的图片内容要能带出来（用于截图类工具）。
     */
    @Test
    void callToolOutputCarriesImageContent() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode())
                .handle("tools/call", p -> readJson("""
                        {"content": [
                            {"type": "image", "data": "aGVsbG8=", "mimeType": "image/png"}
                        ], "isError": false}
                        """));
        McpClient client = new McpClient("demo", transport);
        client.initialize();

        var output = client.callToolOutput("take_screenshot", "{}");

        assertTrue(output.text().contains("mimeType=image/png"));
        assertEquals(1, output.imageParts().size());
        assertEquals("image_base64", output.imageParts().get(0).type());
        assertEquals("aGVsbG8=", output.imageParts().get(0).imageBase64());
        client.close();
    }

    /**
     * server 标记 isError 的结果加显式错误前缀。
     * 否则模型会把错误信息当成正常结果继续推理。
     */
    @Test
    void callToolWrapsIsErrorWithExplicitPrefix() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode())
                .handle("tools/call", p -> readJson("""
                        {"content": [{"type": "text", "text": "no such file"}], "isError": true}
                        """));
        McpClient client = new McpClient("demo", transport);
        client.initialize();

        var output = client.callToolOutput("read_file", "{\"path\":\"x\"}");
        String result = output.text();
        assertTrue(result.startsWith("MCP 工具返回错误"), "isError=true 应前置错误标识: " + result);
        assertTrue(result.contains("no such file"));
        assertFalse(output.successful());
        assertTrue(output.discoveredUrls().isEmpty());
        client.close();
    }

    /**
     * 非文本内容有兜底表示，不会丢失或崩溃。
     */
    @Test
    void callToolFallsBackForNonTextContent() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode())
                .handle("tools/call", p -> readJson("""
                        {"content": [
                            {"type": "image", "data": "AAA", "mimeType": "image/png"},
                            {"type": "resource", "resource": {"uri": "file://x"}}
                        ], "isError": false}
                        """));
        McpClient client = new McpClient("demo", transport);
        client.initialize();

        String result = client.callTool("snap", "{}");
        assertTrue(result.contains("[此工具返回了 image"));
        assertTrue(result.contains("take_snapshot"));
        assertTrue(result.contains("[此工具返回了 resource"));
        client.close();
    }

    /**
     * 初始化超时可通过系统属性调整。
     * 首次 npx 拉包或 Chrome 冷启很慢时需要调长。
     */
    @Test
    void initializeTimeoutCanBeOverriddenBySystemProperty() {
        String previous = System.getProperty("paicli.mcp.initialize.timeout.seconds");
        try {
            System.setProperty("paicli.mcp.initialize.timeout.seconds", "17");
            assertEquals(17, McpClient.initializeTimeoutSeconds());
        } finally {
            if (previous == null) {
                System.clearProperty("paicli.mcp.initialize.timeout.seconds");
            } else {
                System.setProperty("paicli.mcp.initialize.timeout.seconds", previous);
            }
        }
    }

    /**
     * 关闭是尽力而为：server 不响应时不能把关闭流程阻塞住。
     * 否则退出 CLI 时会卡死。
     */
    @Test
    void closeIsBestEffortAndDoesNotBlockOnServerSilence() throws Exception {
        // close 不再发 shutdown notification（server 卡死时会让 PaiCLI 退出阻塞）。
        // 关闭语义改由 transport 层承担：stdio = stdin EOF + destroy；HTTP = DELETE session。
        // 这里验证 close 不会因为 server 不响应 shutdown 而 throw / hang。
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode());
        McpClient client = new McpClient("demo", transport);
        client.initialize();
        int before = transport.sentMessages().size();

        long start = System.currentTimeMillis();
        client.close();
        long elapsed = System.currentTimeMillis() - start;

        assertTrue(elapsed < 2000, "close 应秒级返回，不应阻塞");
        // 应该没有新消息被发出
        assertEquals(before, transport.sentMessages().size(),
                "close 不再发 shutdown 通知，sent 列表不应增长");
    }

    /**
     * 资源列表转换成内部结构。
     */
    @Test
    void listResourcesConvertsServerResources() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> readJson("""
                        {"capabilities":{"resources":{"listChanged":true}}}
                        """))
                .handle("resources/list", p -> readJson("""
                        {"resources":[
                          {"uri":"file://README.md","name":"README.md","description":"docs","mimeType":"text/markdown","size":42}
                        ]}
                        """));
        McpClient client = new McpClient("fs", transport);
        client.initialize();

        List<McpResourceDescriptor> resources = client.listResources();

        assertTrue(client.supportsResources());
        assertEquals(1, resources.size());
        assertEquals("fs", resources.get(0).serverName());
        assertEquals("file://README.md", resources.get(0).uri());
        assertEquals("text/markdown", resources.get(0).mimeType());
        client.close();
    }

    /**
     * server 不支持 resources 时（method not found）按空列表处理，不当作错误。
     * MCP 的能力是可选的，缺失是正常情况。
     */
    @Test
    void listResourcesTreatsMethodNotFoundAsEmptyList() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode());
        McpClient client = new McpClient("fs", transport);
        client.initialize();

        assertTrue(client.listResources().isEmpty());
        client.close();
    }

    /**
     * 读取资源返回文本内容。
     */
    @Test
    void readResourceReturnsTextContents() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> MAPPER.createObjectNode())
                .handle("resources/read", p -> readJson("""
                        {"contents":[{"uri":"file://README.md","mimeType":"text/markdown","text":"hello"}]}
                        """));
        McpClient client = new McpClient("fs", transport);
        client.initialize();

        List<McpResourceContent> contents = client.readResource("file://README.md");

        assertEquals(1, contents.size());
        assertEquals("hello", contents.get(0).text());
        assertTrue(McpClient.formatResourceContents(contents).contains("<resource uri=\"file://README.md\""));
        client.close();
    }

    /**
     * prompts 列表格式化成摘要。
     */
    @Test
    void listPromptsFormatsPromptSummaries() throws Exception {
        InMemoryTransport transport = new InMemoryTransport()
                .handle("initialize", p -> readJson("""
                        {"capabilities":{"prompts":{"listChanged":true}}}
                        """))
                .handle("prompts/list", p -> readJson("""
                        {"prompts":[{"name":"review","title":"Review","description":"Review code"}]}
                        """));
        McpClient client = new McpClient("svc", transport);
        client.initialize();

        List<String> prompts = client.listPrompts();

        assertTrue(client.supportsPrompts());
        assertEquals(List.of("Review (review) - Review code"), prompts);
        client.close();
    }

    private static JsonNode readJson(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}

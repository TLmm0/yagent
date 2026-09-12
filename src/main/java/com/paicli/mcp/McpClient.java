package com.paicli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paicli.mcp.jsonrpc.JsonRpcClient;
import com.paicli.mcp.jsonrpc.JsonRpcException;
import com.paicli.mcp.protocol.McpCallToolRequest;
import com.paicli.mcp.protocol.McpCallToolResult;
import com.paicli.mcp.protocol.McpInitializeRequest;
import com.paicli.mcp.protocol.McpProtocol;
import com.paicli.mcp.protocol.McpSchemaSanitizer;
import com.paicli.mcp.protocol.McpToolDescriptor;
import com.paicli.mcp.resources.McpResourceContent;
import com.paicli.mcp.resources.McpResourceDescriptor;
import com.paicli.mcp.transport.McpTransport;
import com.paicli.tool.ToolOutput;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public class McpClient implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int DEFAULT_INITIALIZE_TIMEOUT_SECONDS = 60;
    private static final String INITIALIZE_TIMEOUT_PROPERTY = "paicli.mcp.initialize.timeout.seconds";
    private static final String INITIALIZE_TIMEOUT_ENV = "PAICLI_MCP_INITIALIZE_TIMEOUT_SECONDS";
    private static final int DEFAULT_DISCOVER_TIMEOUT_SECONDS = 5;
    private static final String DISCOVER_TIMEOUT_PROPERTY = "paicli.mcp.discover.timeout.seconds";
    private static final String DISCOVER_TIMEOUT_ENV = "PAICLI_MCP_DISCOVER_TIMEOUT_SECONDS";

    private final String serverName;
    private final JsonRpcClient rpc;
    private final McpTransport transport;
    private volatile JsonNode serverCapabilities = JsonNodeFactory.instance.objectNode();
    private volatile McpProtocol.Era era = McpProtocol.Era.LEGACY;
    private volatile String protocolVersion = McpProtocol.LEGACY_VERSION;
    private volatile String serverInstructions = "";

    public McpClient(String serverName, McpTransport transport) {
        this.serverName = serverName;
        this.transport = transport;
        this.rpc = new JsonRpcClient(transport);
    }

    /**
     * 连上 server 并确定用哪一代协议说话。
     *
     * <p>本客户端是 <b>dual-era</b>：先发 {@code server/discover} 探测，成功就走 modern
     * （无握手，版本与身份随每个请求的 {@code _meta} 走）；探测失败则回落 legacy
     * （{@code initialize} + {@code notifications/initialized}）。</p>
     *
     * <p><b>为什么不能只实现 modern</b>：规范的兼容矩阵里「modern 客户端 + legacy server」
     * 是明确失败的，而当前生态里绝大多数 server 仍是 legacy。只刷版本号等于把现在能连的
     * server 全断掉。</p>
     *
     * <p>探测的判据是<b>错误的种类而不是有没有错</b>：收到
     * {@link McpProtocol#ERROR_UNSUPPORTED_PROTOCOL_VERSION} 说明对面认得新错误码，
     * 那是 modern server 只是版本没谈拢，应当从 {@code data.supported} 里挑一个重试，
     * <b>不能</b>回落 legacy；收到别的错误（典型是 {@code -32601} method not found）
     * 或超时，才说明对面是 legacy。</p>
     */
    public void initialize() throws IOException {
        if (negotiateModern()) {
            return;
        }
        initializeLegacy();
    }

    /** @return true 表示已确定走 modern 并完成协商；false 表示应回落 legacy。 */
    private boolean negotiateModern() {
        String candidate = McpProtocol.MODERN_VERSION;
        try {
            JsonNode result = rpc.request(
                    McpProtocol.METHOD_DISCOVER,
                    McpProtocol.discoverParams(candidate),
                    discoverTimeoutSeconds());
            List<String> supported = McpProtocol.versionList(
                    result == null ? null : result.get("supportedVersions"));
            // supportedVersions 缺失时按「它答了 discover 就是 modern」处理，沿用本端请求的版本。
            String agreed = supported.isEmpty() ? candidate : McpProtocol.negotiate(supported);
            if (agreed == null) {
                // 对面是 modern，但和本端没有共同版本。回落 legacy 是唯一还可能连上的路径。
                return false;
            }
            adoptModern(agreed, result);
            return true;
        } catch (JsonRpcException e) {
            if (e.code() != McpProtocol.ERROR_UNSUPPORTED_PROTOCOL_VERSION) {
                return false;
            }
            String agreed = McpProtocol.negotiate(
                    McpProtocol.versionList(e.data().get("supported")));
            if (agreed == null) {
                return false;
            }
            // 版本谈拢了，但这一轮 discover 没拿到 capabilities，交给后续请求按能力探测。
            adoptModern(agreed, null);
            return true;
        } catch (Exception e) {
            // 超时、传输错误、-32601 等一律视为 legacy server。
            return false;
        }
    }

    private void adoptModern(String version, JsonNode discoverResult) {
        this.era = McpProtocol.Era.MODERN;
        this.protocolVersion = version;
        transport.setProtocolVersion(version);
        if (discoverResult != null) {
            this.serverCapabilities = discoverResult.path("capabilities");
            this.serverInstructions = discoverResult.path("instructions").asText("");
        }
    }

    private void initializeLegacy() throws IOException {
        this.era = McpProtocol.Era.LEGACY;
        this.protocolVersion = McpProtocol.LEGACY_VERSION;
        transport.setProtocolVersion(McpProtocol.LEGACY_VERSION);
        JsonNode result = rpc.request(
                McpProtocol.METHOD_INITIALIZE, McpInitializeRequest.toJson(), initializeTimeoutSeconds());
        serverCapabilities = result == null ? JsonNodeFactory.instance.objectNode() : result.path("capabilities");
        rpc.sendNotification(McpProtocol.METHOD_INITIALIZED, JsonNodeFactory.instance.objectNode());
    }

    /**
     * 所有业务请求的统一出口：modern 形态下给 params 挂上 {@code _meta}。
     *
     * <p>集中在这里注入，而不是在七个调用点各写一遍——漏掉任何一个，
     * modern server 都会以「缺少必需的 _meta」拒掉那个方法，而且只在运行时暴露。</p>
     */
    private JsonNode request(String method, ObjectNode params, long timeoutSeconds) throws IOException {
        if (era == McpProtocol.Era.MODERN) {
            params.set(McpProtocol.META, McpProtocol.clientMeta(protocolVersion));
        }
        return rpc.request(method, params, timeoutSeconds);
    }

    /** 当前协商出来的协议形态。 */
    public McpProtocol.Era era() {
        return era;
    }

    /** 当前生效的协议版本号。 */
    public String protocolVersion() {
        return protocolVersion;
    }

    /** modern server 通过 {@code DiscoverResult.instructions} 给模型的使用建议；legacy 下为空。 */
    public String serverInstructions() {
        return serverInstructions;
    }

    /**
     * discover 探针的超时。必须比 {@link #initializeTimeoutSeconds()} 短得多——
     * 它是接每个 legacy server 都要先白等一次的固定开销，长了会拖慢启动首屏。
     */
    static int discoverTimeoutSeconds() {
        String configured = System.getProperty(DISCOVER_TIMEOUT_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(DISCOVER_TIMEOUT_ENV);
        }
        if (configured == null || configured.isBlank()) {
            return DEFAULT_DISCOVER_TIMEOUT_SECONDS;
        }
        try {
            int seconds = Integer.parseInt(configured.trim());
            return seconds > 0 ? seconds : DEFAULT_DISCOVER_TIMEOUT_SECONDS;
        } catch (NumberFormatException ignored) {
            return DEFAULT_DISCOVER_TIMEOUT_SECONDS;
        }
    }

    static int initializeTimeoutSeconds() {
        String configured = System.getProperty(INITIALIZE_TIMEOUT_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(INITIALIZE_TIMEOUT_ENV);
        }
        if (configured == null || configured.isBlank()) {
            return DEFAULT_INITIALIZE_TIMEOUT_SECONDS;
        }
        try {
            int seconds = Integer.parseInt(configured.trim());
            return seconds > 0 ? seconds : DEFAULT_INITIALIZE_TIMEOUT_SECONDS;
        } catch (NumberFormatException ignored) {
            return DEFAULT_INITIALIZE_TIMEOUT_SECONDS;
        }
    }

    public boolean supportsResources() {
        return serverCapabilities.has("resources");
    }

    public boolean supportsPrompts() {
        return serverCapabilities.has("prompts");
    }

    public List<McpToolDescriptor> listTools() throws IOException {
        JsonNode result = request("tools/list", JsonNodeFactory.instance.objectNode(), 30);
        JsonNode tools = result.path("tools");
        if (!tools.isArray()) {
            return List.of();
        }
        List<McpToolDescriptor> descriptors = new ArrayList<>();
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText("");
            if (name.isBlank()) {
                continue;
            }
            String description = tool.path("description").asText("");
            JsonNode schema = McpSchemaSanitizer.sanitize(tool.path("inputSchema"));
            descriptors.add(new McpToolDescriptor(
                    serverName,
                    name,
                    McpToolDescriptor.namespaced(serverName, name),
                    description,
                    schema
            ));
        }
        return descriptors;
    }

    public String callTool(String toolName, String argumentsJson) throws IOException {
        return callToolOutput(toolName, argumentsJson).text();
    }

    public ToolOutput callToolOutput(String toolName, String argumentsJson) throws IOException {
        JsonNode args;
        if (argumentsJson == null || argumentsJson.isBlank()) {
            args = JsonNodeFactory.instance.objectNode();
        } else {
            args = MAPPER.readTree(argumentsJson);
        }
        ObjectNode params = McpCallToolRequest.toJson(toolName, args);
        JsonNode result = request("tools/call", params, 60);
        McpCallToolResult callResult = MAPPER.treeToValue(result, McpCallToolResult.class);
        ToolOutput output = callResult.toToolOutput();
        if (callResult.isError()) {
            return ToolOutput.failure("MCP 工具返回错误: " + output.text(), output.imageParts());
        }
        return output;
    }

    public List<McpResourceDescriptor> listResources() throws IOException {
        try {
            JsonNode result = request("resources/list", JsonNodeFactory.instance.objectNode(), 30);
            JsonNode resources = result.path("resources");
            if (!resources.isArray()) {
                return List.of();
            }
            List<McpResourceDescriptor> descriptors = new ArrayList<>();
            for (JsonNode resource : resources) {
                McpResourceDescriptor descriptor = McpResourceDescriptor.fromJson(serverName, resource);
                if (descriptor != null) {
                    descriptors.add(descriptor);
                }
            }
            return descriptors;
        } catch (JsonRpcException e) {
            if (e.code() == -32601) {
                return List.of();
            }
            throw e;
        }
    }

    public List<McpResourceContent> readResource(String uri) throws IOException {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("uri", uri);
        JsonNode result = request("resources/read", params, 60);
        JsonNode contents = result.path("contents");
        if (!contents.isArray()) {
            return List.of();
        }
        List<McpResourceContent> resourceContents = new ArrayList<>();
        for (JsonNode content : contents) {
            McpResourceContent resourceContent = McpResourceContent.fromJson(content);
            if (resourceContent != null) {
                resourceContents.add(resourceContent);
            }
        }
        return resourceContents;
    }

    public void subscribeResource(String uri) throws IOException {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("uri", uri);
        request("resources/subscribe", params, 30);
    }

    public List<String> listPrompts() throws IOException {
        try {
            JsonNode result = request("prompts/list", JsonNodeFactory.instance.objectNode(), 30);
            JsonNode prompts = result.path("prompts");
            if (!prompts.isArray()) {
                return List.of();
            }
            List<String> lines = new ArrayList<>();
            for (JsonNode prompt : prompts) {
                String name = prompt.path("name").asText("");
                if (name.isBlank()) {
                    continue;
                }
                String title = prompt.path("title").asText("");
                String description = prompt.path("description").asText("");
                String display = title.isBlank() ? name : title + " (" + name + ")";
                lines.add(description.isBlank() ? display : display + " - " + description);
            }
            return lines;
        } catch (JsonRpcException e) {
            if (e.code() == -32601) {
                return List.of();
            }
            throw e;
        }
    }

    public void onNotification(Consumer<JsonNode> listener) {
        rpc.onNotification(listener);
    }

    public static String formatResources(List<McpResourceDescriptor> resources) {
        if (resources == null || resources.isEmpty()) {
            return "📭 该 MCP server 暂无 resources";
        }
        StringBuilder sb = new StringBuilder("📚 MCP resources（").append(resources.size()).append("）\n");
        for (McpResourceDescriptor resource : resources) {
            sb.append("- ").append(resource.uri());
            String name = resource.displayName();
            if (name != null && !name.isBlank() && !name.equals(resource.uri())) {
                sb.append(" | ").append(name);
            }
            if (resource.mimeType() != null && !resource.mimeType().isBlank()) {
                sb.append(" | ").append(resource.mimeType());
            }
            if (resource.description() != null && !resource.description().isBlank()) {
                sb.append("\n  ").append(resource.description());
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    public static String formatResourceContents(List<McpResourceContent> contents) {
        if (contents == null || contents.isEmpty()) {
            return "📭 MCP resource 内容为空";
        }
        StringBuilder sb = new StringBuilder();
        for (McpResourceContent content : contents) {
            String mimeType = content.mimeType() == null || content.mimeType().isBlank()
                    ? "application/octet-stream"
                    : content.mimeType();
            sb.append("<resource uri=\"").append(escapeXml(content.uri()))
                    .append("\" mimeType=\"").append(escapeXml(mimeType)).append("\">\n");
            if (content.isText()) {
                sb.append(content.text());
            } else {
                sb.append("[binary resource blob omitted, base64 length=")
                        .append(content.blob() == null ? 0 : content.blob().length())
                        .append(']');
            }
            sb.append("\n</resource>\n");
        }
        return sb.toString().trim();
    }

    private static String escapeXml(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    public List<String> stderrLines() {
        return transport.stderrLines();
    }

    public Long processId() {
        return transport.processId();
    }

    public String transportName() {
        return transport.transportName();
    }

    @Override
    public void close() {
        // 直接走 transport-level 关闭信号：stdio 通过 stdin EOF + 进程销毁；HTTP 通过 DELETE session。
        // 之前会先发 shutdown notification，但当 server 卡死 / 队列堵塞时这条通知会让 close 阻塞 60 秒。
        // 移除后退出更快、行为更可预期；shutdown 语义改由 transport 层承担。
        rpc.close();
    }
}

package com.paicli.mcp.transport;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

public interface McpTransport extends AutoCloseable {
    void send(JsonNode message) throws IOException;

    void onReceive(Consumer<JsonNode> listener);

    default List<String> stderrLines() {
        return List.of();
    }

    default Long processId() {
        return null;
    }

    default String transportName() {
        return "unknown";
    }

    /**
     * 协商出协议版本后由 {@code McpClient} 回调。
     *
     * <p>只有 Streamable HTTP 需要它：规范要求每个请求带 {@code MCP-Protocol-Version} header，
     * 而版本要到探测完才知道。stdio 把版本放在消息体的 {@code _meta} 里，无需实现。</p>
     */
    default void setProtocolVersion(String protocolVersion) {
    }

    @Override
    void close();
}

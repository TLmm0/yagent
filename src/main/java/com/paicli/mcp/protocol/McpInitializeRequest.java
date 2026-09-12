package com.paicli.mcp.protocol;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * legacy 形态（{@code 2025-11-25} 及更早）的握手请求。
 *
 * <p>modern 形态没有握手，版本与身份改由每个请求的 {@code _meta} 承载，见
 * {@link McpProtocol#clientMeta(String)}。这个类只在 dual-era 探测判定对面是
 * legacy server 之后才会用到。</p>
 */
public final class McpInitializeRequest {

    /** @deprecated 用 {@link McpProtocol#LEGACY_VERSION}；保留是为了不破坏既有引用。 */
    @Deprecated
    public static final String PROTOCOL_VERSION = McpProtocol.LEGACY_VERSION;

    private McpInitializeRequest() {
    }

    public static ObjectNode toJson() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("protocolVersion", McpProtocol.LEGACY_VERSION);
        ObjectNode capabilities = root.putObject("capabilities");
        capabilities.putObject("tools");
        ObjectNode clientInfo = root.putObject("clientInfo");
        clientInfo.put("name", McpProtocol.CLIENT_NAME);
        clientInfo.put("version", McpProtocol.CLIENT_VERSION);
        return root;
    }
}

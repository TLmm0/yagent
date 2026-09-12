package com.paicli.mcp.jsonrpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;

public class JsonRpcException extends RuntimeException {
    private final int code;
    private final transient JsonNode data;

    public JsonRpcException(int code, String message) {
        this(code, message, null);
    }

    /**
     * @param data JSON-RPC error 的 {@code data} 字段。协议协商要靠它——
     *             {@code UnsupportedProtocolVersionError} 把 server 支持的版本列在
     *             {@code data.supported} 里，丢掉这个字段就没法挑版本重试。
     */
    public JsonRpcException(int code, String message, JsonNode data) {
        super(message);
        this.code = code;
        this.data = data == null ? NullNode.getInstance() : data;
    }

    public int code() {
        return code;
    }

    /** 永不为 null；字段缺失时是 {@link NullNode}。 */
    public JsonNode data() {
        return data;
    }
}

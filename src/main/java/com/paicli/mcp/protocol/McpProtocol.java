package com.paicli.mcp.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * MCP 协议版本常量与两代握手形态的差异。
 *
 * <p>MCP 在 {@code 2026-07-28} 这一版做了结构性改动：<b>取消了 initialize 握手</b>。
 * 规范把两代分别叫作：</p>
 *
 * <ul>
 *   <li><b>legacy</b>（{@code 2025-11-25} 及更早）：先 {@code initialize} 建立会话，
 *       再补一条 {@code notifications/initialized}，之后所有请求都在这个会话里。
 *       server 必须记住 session。</li>
 *   <li><b>modern</b>（{@code 2026-07-28} 起）：没有握手。<b>每个请求自己在 {@code _meta}
 *       里带协议版本和客户端身份</b>，server 完全无状态——这正是改版的动机：握手式协议
 *       逼着 server 记会话，HTTP 上要粘性路由、不好横向扩。</li>
 * </ul>
 *
 * <p>版本不匹配不再是握手期一次性失败，而是每个请求都可能被拒：server 回
 * {@link #ERROR_UNSUPPORTED_PROTOCOL_VERSION}，并在 {@code data.supported} 里列出它支持的版本，
 * 由客户端挑一个重试。</p>
 *
 * <p><b>本客户端是 dual-era</b>：先用 {@link #METHOD_DISCOVER} 探测，能走 modern 就走，
 * 否则回落 legacy。不能只实现 modern——规范的兼容矩阵里
 * 「modern 客户端 + legacy server」是明确失败的，而生态里绝大多数 server 仍是 legacy。
 * 探测与回落逻辑见 {@code McpClient.initialize()}。</p>
 */
public final class McpProtocol {

    /** 无握手的当前协议版本。每个请求在 {@code _meta} 里声明它。 */
    public static final String MODERN_VERSION = "2026-07-28";

    /** 回落用的握手期协议版本，也是本客户端在 legacy 模式下声明的版本。 */
    public static final String LEGACY_VERSION = "2025-03-26";

    /** 本客户端能以 modern 形态说话的版本，按优先级从高到低。 */
    public static final List<String> SUPPORTED_MODERN_VERSIONS = List.of(MODERN_VERSION);

    public static final String CLIENT_NAME = "paicli";
    public static final String CLIENT_VERSION = "11.0.0";

    /** modern 形态下承载版本与身份的 params 字段。 */
    public static final String META = "_meta";
    public static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    public static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    public static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    public static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";

    /** server MUST 实现的能力探测方法；同时是 stdio 上区分两代 server 的探针。 */
    public static final String METHOD_DISCOVER = "server/discover";
    public static final String METHOD_INITIALIZE = "initialize";
    public static final String METHOD_INITIALIZED = "notifications/initialized";

    /**
     * {@code UnsupportedProtocolVersionError}。
     * 收到它说明<b>对面是 modern server</b>（认得新错误码），只是版本没谈拢——
     * 这时不能回落 legacy，应该从 {@code data.supported} 里挑一个版本重试。
     */
    public static final int ERROR_UNSUPPORTED_PROTOCOL_VERSION = -32022;

    /** 客户端最终选定的说话形态。 */
    public enum Era {
        MODERN,
        LEGACY
    }

    private McpProtocol() {
    }

    /** modern 形态下每个请求都要带的 {@code _meta}。 */
    public static ObjectNode clientMeta(String protocolVersion) {
        ObjectNode meta = JsonNodeFactory.instance.objectNode();
        meta.put(META_PROTOCOL_VERSION, protocolVersion);
        ObjectNode clientInfo = meta.putObject(META_CLIENT_INFO);
        clientInfo.put("name", CLIENT_NAME);
        clientInfo.put("version", CLIENT_VERSION);
        meta.putObject(META_CLIENT_CAPABILITIES);
        return meta;
    }

    /** {@code server/discover} 的 params：除 {@code _meta} 外没有别的字段。 */
    public static ObjectNode discoverParams(String protocolVersion) {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.set(META, clientMeta(protocolVersion));
        return params;
    }

    /**
     * 从 {@code DiscoverResult.supportedVersions} 或 {@code UnsupportedProtocolVersionError.data.supported}
     * 里取版本列表。字段缺失或不是数组时返回空列表，交由调用方回落。
     */
    public static List<String> versionList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> versions = new ArrayList<>();
        for (JsonNode item : node) {
            String value = item.asText("");
            if (!value.isBlank()) {
                versions.add(value);
            }
        }
        return List.copyOf(versions);
    }

    /**
     * 从 server 支持的版本里挑一个本客户端也能说的，按本端优先级取第一个命中；
     * 没有交集返回 {@code null}，调用方应回落 legacy。
     */
    public static String negotiate(List<String> serverVersions) {
        if (serverVersions == null || serverVersions.isEmpty()) {
            return null;
        }
        for (String candidate : SUPPORTED_MODERN_VERSIONS) {
            if (serverVersions.contains(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}

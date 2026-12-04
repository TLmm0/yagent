package com.paicli.runtime.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RuntimeApiServer implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final RuntimeThreadStore store;
    private final TurnRunner runner;
    private final Path defaultWorkspace;
    private final String apiKey;
    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "paicli-runtime-api");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 跑一轮。workspace 是这个 thread 的工作目录：建 thread 时指定的，没指定就是服务的启动目录。
     */
    @FunctionalInterface
    public interface TurnRunner {
        String run(String input, Path workspace) throws Exception;
    }

    public RuntimeApiServer(RuntimeThreadStore store, TurnRunner runner, int port, String apiKey) throws IOException {
        this(store, runner, port, apiKey, Path.of(".").toAbsolutePath().normalize());
    }

    public RuntimeApiServer(RuntimeThreadStore store, TurnRunner runner, int port, String apiKey,
                            Path defaultWorkspace) throws IOException {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Runtime API 需要配置 PAICLI_RUNTIME_API_KEY 或 -Dpaicli.runtime.api.key");
        }
        this.store = store;
        this.runner = runner;
        this.defaultWorkspace = defaultWorkspace;
        this.apiKey = apiKey;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.server.createContext("/v1/threads", this::handleThreads);
        this.server.setExecutor(executor);
    }

    public static String configuredApiKey() {
        String configured = System.getProperty("paicli.runtime.api.key");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("PAICLI_RUNTIME_API_KEY");
        }
        return configured;
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handleThreads(HttpExchange exchange) throws IOException {
        try {
            if (!authorized(exchange)) {
                writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("POST".equals(method) && "/v1/threads".equals(path)) {
                handleCreateThread(exchange);
                return;
            }
            if ("POST".equals(method) && path.matches("/v1/threads/[^/]+/turns")) {
                handleTurn(exchange, threadId(path));
                return;
            }
            if ("GET".equals(method) && path.matches("/v1/threads/[^/]+/events")) {
                handleEvents(exchange, threadId(path));
                return;
            }
            writeJson(exchange, 404, "{\"error\":\"not_found\"}");
        } catch (Exception e) {
            writeJson(exchange, 500, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        }
    }

    /**
     * 建 thread，可选 {"workspace": "/绝对路径"} 指定工作目录（网页工作台选文件夹用）。
     * 响应里总是带上实际生效的工作目录：调用方据此确认服务端认了这个参数，老版本不认时不会悄悄在启动目录里干活。
     */
    private void handleCreateThread(HttpExchange exchange) throws IOException {
        String requested = readJson(exchange.getRequestBody()).path("workspace").asText("");
        Path workspace = defaultWorkspace;
        if (!requested.isBlank()) {
            Path candidate = Path.of(requested);
            if (!candidate.isAbsolute() || !Files.isDirectory(candidate)) {
                writeJson(exchange, 400, "{\"error\":\"workspace_invalid\",\"message\":\"工作目录必须是已存在目录的绝对路径\"}");
                return;
            }
            workspace = candidate.toRealPath();
            if (workspace.getParent() == null) {
                writeJson(exchange, 400, "{\"error\":\"workspace_invalid\",\"message\":\"不能把文件系统根目录当工作目录\"}");
                return;
            }
        }
        String id = store.createThread(workspace.toString());
        writeJson(exchange, 200, "{\"id\":\"" + id + "\",\"object\":\"thread\",\"workspace\":\""
                + escape(workspace.toString()) + "\"}");
    }

    private static JsonNode readJson(InputStream body) throws IOException {
        byte[] bytes = body.readAllBytes();
        return bytes.length == 0 ? MAPPER.createObjectNode() : MAPPER.readTree(bytes);
    }

    private void handleTurn(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        JsonNode body = MAPPER.readTree(exchange.getRequestBody());
        String input = body.path("input").asText("");
        if (input.isBlank()) {
            writeJson(exchange, 400, "{\"error\":\"input_required\"}");
            return;
        }
        String turnId = "turn_" + Long.toHexString(System.nanoTime());
        store.appendEvent(threadId, "turn.started",
                "{\"turn_id\":\"" + turnId + "\",\"input\":\"" + escape(input) + "\"}");
        String workspace = store.workspace(threadId);
        Path turnWorkspace = workspace == null ? defaultWorkspace : Path.of(workspace);
        executor.submit(() -> runTurn(threadId, turnId, input, turnWorkspace));
        writeJson(exchange, 202, "{\"id\":\"" + turnId + "\",\"object\":\"turn\",\"status\":\"running\"}");
    }

    private void runTurn(String threadId, String turnId, String input, Path workspace) {
        try {
            String result = runner.run(input, workspace);
            store.appendEvent(threadId, "message.delta",
                    "{\"turn_id\":\"" + turnId + "\",\"content\":\"" + escape(result) + "\"}");
            store.appendEvent(threadId, "turn.completed",
                    "{\"turn_id\":\"" + turnId + "\",\"status\":\"completed\"}");
        } catch (Exception e) {
            store.appendEvent(threadId, "turn.failed",
                    "{\"turn_id\":\"" + turnId + "\",\"error\":\"" + escape(e.getMessage()) + "\"}");
        }
    }

    private void handleEvents(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        long after = parseAfter(exchange.getRequestURI().getQuery());
        List<RuntimeEvent> events = store.events(threadId, after);
        byte[] body = formatSse(events).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    private boolean authorized(HttpExchange exchange) {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        String direct = exchange.getRequestHeaders().getFirst("X-PaiCLI-API-Key");
        return ("Bearer " + apiKey).equals(auth) || apiKey.equals(direct);
    }

    private static String threadId(String path) {
        String[] parts = path.split("/");
        return parts.length >= 4 ? parts[3] : "";
    }

    private static long parseAfter(String query) {
        if (query == null || query.isBlank()) {
            return 0;
        }
        for (String part : query.split("&")) {
            if (part.startsWith("after=")) {
                try {
                    return Long.parseLong(part.substring("after=".length()));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static String formatSse(List<RuntimeEvent> events) {
        StringBuilder sb = new StringBuilder();
        for (RuntimeEvent event : events) {
            sb.append("id: ").append(event.id()).append('\n');
            sb.append("event: ").append(event.type()).append('\n');
            sb.append("data: ").append(event.data()).append("\n\n");
        }
        return sb.toString();
    }

    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}

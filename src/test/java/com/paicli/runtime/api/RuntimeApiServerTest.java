package com.paicli.runtime.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeApiServerTest {

    /**
     * Runtime API 的三个端点：建 thread、提交 turn、SSE 读事件流。
     */
    @Test
    void exposesThreadTurnAndSseEvents(@TempDir Path tempDir) throws Exception {
        try (RuntimeThreadStore store = new RuntimeThreadStore(tempDir.resolve("runtime.db"));
             RuntimeApiServer server = new RuntimeApiServer(store, (prompt, workspace) -> "reply:" + prompt, 0, "secret")) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();

            HttpResponse<String> created = client.send(request(base + "/v1/threads", "POST", "")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, created.statusCode());
            String threadId = extract(created.body(), "thread_");

            HttpResponse<String> turn = client.send(request(base + "/v1/threads/" + threadId + "/turns", "POST",
                            "{\"input\":\"hello\"}").build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(202, turn.statusCode());

            String events = waitForEvents(client, base, threadId);
            assertTrue(events.contains("event: turn.started"));
            assertTrue(events.contains("event: message.delta"));
            assertTrue(events.contains("reply:hello"));
            assertTrue(events.contains("event: turn.completed"));
        }
    }

    /**
     * 缺 API Key 时拒绝。
     * Runtime API 只监听 127.0.0.1 且强制鉴权，两道都不能少。
     */
    @Test
    void rejectsMissingApiKey(@TempDir Path tempDir) throws Exception {
        try (RuntimeThreadStore store = new RuntimeThreadStore(tempDir.resolve("runtime.db"));
             RuntimeApiServer server = new RuntimeApiServer(store, (prompt, workspace) -> "x", 0, "secret")) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/v1/threads"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(3))
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(401, response.statusCode());
        }
    }

    /**
     * 建 thread 时指定工作目录（网页工作台选文件夹）：这个 thread 的每一轮都在那里跑，响应里带回实际生效的目录。
     * 不指定时带回服务的启动目录——调用方靠这个字段确认服务端认了参数，老版本不认时不会悄悄在启动目录里干活。
     */
    @Test
    void threadsRunInTheirOwnWorkspace(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("my project"));
        Path started = Files.createDirectories(tempDir.resolve("started"));
        CopyOnWriteArrayList<Path> seen = new CopyOnWriteArrayList<>();
        try (RuntimeThreadStore store = new RuntimeThreadStore(tempDir.resolve("runtime.db"));
             RuntimeApiServer server = new RuntimeApiServer(store, (prompt, workspace) -> {
                 seen.add(workspace);
                 return "ok";
             }, 0, "secret", started)) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();

            HttpResponse<String> created = client.send(request(base + "/v1/threads", "POST",
                    "{\"workspace\":\"" + project + "\"}").build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, created.statusCode());
            assertTrue(created.body().contains("\"workspace\":\"" + project.toRealPath() + "\""), created.body());
            String threadId = extract(created.body(), "thread_");
            client.send(request(base + "/v1/threads/" + threadId + "/turns", "POST", "{\"input\":\"hi\"}").build(),
                    HttpResponse.BodyHandlers.ofString());
            waitForEvents(client, base, threadId);
            assertEquals(project.toRealPath(), seen.get(0));
            assertTrue(store.events(threadId, 0).get(0).data().contains(project.toRealPath().toString()));

            HttpResponse<String> plain = client.send(request(base + "/v1/threads", "POST", "").build(),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(plain.body().contains("\"workspace\":\"" + started + "\""), plain.body());
            String plainId = extract(plain.body(), "thread_");
            client.send(request(base + "/v1/threads/" + plainId + "/turns", "POST", "{\"input\":\"hi\"}").build(),
                    HttpResponse.BodyHandlers.ofString());
            waitForEvents(client, base, plainId);
            assertEquals(started, seen.get(1));
        }
    }

    /** 相对路径、不存在的目录、文件系统根目录都不收 */
    @Test
    void rejectsInvalidWorkspaces(@TempDir Path tempDir) throws Exception {
        Path file = Files.writeString(tempDir.resolve("a.txt"), "x");
        try (RuntimeThreadStore store = new RuntimeThreadStore(tempDir.resolve("runtime.db"));
             RuntimeApiServer server = new RuntimeApiServer(store, (prompt, workspace) -> "x", 0, "secret")) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();
            for (String workspace : new String[]{"relative/dir", tempDir.resolve("missing").toString(), file.toString(), "/"}) {
                HttpResponse<String> response = client.send(request(base + "/v1/threads", "POST",
                        "{\"workspace\":\"" + workspace + "\"}").build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(400, response.statusCode(), workspace);
                assertTrue(response.body().contains("workspace_invalid"), response.body());
            }
        }
    }

    /** workspace 列是后加的：老库打开时补上，老 thread 的工作目录是 NULL */
    @Test
    void addsTheWorkspaceColumnToOldDatabases(@TempDir Path tempDir) throws Exception {
        Path db = tempDir.resolve("runtime.db");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE runtime_threads (id TEXT PRIMARY KEY, created_at TEXT NOT NULL)");
            stmt.execute("INSERT INTO runtime_threads (id, created_at) VALUES ('thread_old', '2026-10-01T00:00:00Z')");
        }
        try (RuntimeThreadStore store = new RuntimeThreadStore(db)) {
            assertTrue(store.exists("thread_old"));
            assertNull(store.workspace("thread_old"));
            String id = store.createThread(tempDir.toString());
            assertEquals(tempDir.toString(), store.workspace(id));
        }
    }

    private static HttpRequest.Builder request(String url, String method, String body) {
        HttpRequest.BodyPublisher publisher = body == null || body.isEmpty()
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(3))
                .header("Authorization", "Bearer secret")
                .header("Content-Type", "application/json")
                .method(method, publisher);
    }

    private static String waitForEvents(HttpClient client, String base, String threadId) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = client.send(request(base + "/v1/threads/" + threadId + "/events", "GET", "")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.body().contains("turn.completed")) {
                return response.body();
            }
            Thread.sleep(30);
        }
        fail("events did not complete");
        return "";
    }

    private static String extract(String body, String prefix) {
        int start = body.indexOf(prefix);
        assertTrue(start >= 0, body);
        int end = body.indexOf('"', start);
        return body.substring(start, end);
    }
}

package com.paicli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.browser.BrowserConnector;
import com.paicli.mcp.protocol.McpToolDescriptor;
import com.paicli.web.SearchProvider;
import com.paicli.web.SearchResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolRegistryTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 工具执行结果要带结构化的成功/失败状态，而不只是一段文本。
     * 失败时 discoveredUrls 必须为空 —— 失败的调用不能为后续轮次授信 URL。
     */
    @Test
    void executionResultCarriesTypedFailureStatus() {
        ToolRegistry registry = new ToolRegistry();

        ToolOutput output = registry.executeToolOutput("missing_tool", "{}");
        ToolRegistry.ToolExecutionResult result = registry.executeTools(List.of(
                new ToolRegistry.ToolInvocation("missing", "missing_tool", "{}"))).get(0);

        assertFalse(output.successful());
        assertFalse(result.successful());
        assertTrue(result.discoveredUrls().isEmpty());
    }

    /**
     * execute_command 在项目根目录下执行，而不是 JVM 的当前目录。
     */
    @Test
    void shouldRunCommandInProjectDirectory(@TempDir Path tempDir) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("execute_command", "{\"command\":\"pwd\"}");

        assertTrue(result.contains(tempDir.toString()));
    }

    /**
     * 超出项目根的大范围文件系统扫描被策略拒绝。
     * PathGuard 是主防线：用户也无法批准被策略拒掉的请求。
     */
    @Test
    void shouldRejectBroadFilesystemScan() {
        ToolRegistry registry = new ToolRegistry();

        String result = registry.executeTool("execute_command", "{\"command\":\"find / -name \\\"pom.xml\\\" -type f | head -20\"}");

        assertTrue(result.contains("策略拒绝"));
    }

    /**
     * read_file 按 offset/limit 只读指定行段，并标注 lines M-N of TOTAL。
     * 范围外的行不能出现在结果里 —— 这是控制上下文开销的关键。
     */
    @Test
    void shouldReadRequestedLineRange(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("Sample.java");
        Files.writeString(file, String.join("\n",
                "class Sample {",
                "  void first() {}",
                "  void second() {}",
                "}"));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("read_file", "{\"path\":\"Sample.java\",\"offset\":2,\"limit\":2}");

        assertTrue(result.contains("lines 2-3 of 4"));
        assertTrue(result.contains("2 |   void first() {}"));
        assertTrue(result.contains("3 |   void second() {}"));
        assertTrue(!result.contains("class Sample {"));
    }

    /**
     * glob_files 按 pattern 匹配项目内文件，不命中的不返回。
     */
    @Test
    void shouldGlobFilesInsideProject(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("src/main/java/com/example"));
        Files.writeString(tempDir.resolve("src/main/java/com/example/UserService.java"), "class UserService {}\n");
        Files.writeString(tempDir.resolve("README.md"), "# demo\n");
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("glob_files", "{\"pattern\":\"**/*Service.java\"}");

        assertTrue(result.contains("src/main/java/com/example/UserService.java"));
        assertTrue(!result.contains("README.md"));
    }

    /**
     * 根目录下的文件可以直接按文件名匹配到（无需路径前缀）。
     */
    @Test
    void shouldGlobRootFileByName(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("README.md"), "# demo\n");
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("glob_files", "{\"pattern\":\"README.md\"}");

        assertTrue(result.contains("README.md"));
    }

    /**
     * grep_code 返回 文件:行号 以及带 > 标记的命中行和周围上下文。
     */
    @Test
    void shouldGrepCodeWithLineNumbersAndContext(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("src/main/java/com/example"));
        Files.writeString(tempDir.resolve("src/main/java/com/example/UserService.java"), String.join("\n",
                "class UserService {",
                "  User getUserById(String id) {",
                "    return repository.findById(id);",
                "  }",
                "}"));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("grep_code",
                "{\"pattern\":\"getUserById\",\"glob\":\"**/*.java\",\"context_lines\":1}");

        assertTrue(result.contains("src/main/java/com/example/UserService.java:2"));
        assertTrue(result.contains(">    2 |   User getUserById(String id) {"));
        assertTrue(result.contains("     3 |     return repository.findById(id);"));
    }

    /**
     * grep 要跳过 node_modules 这类依赖目录。
     * 否则一次搜索就会被第三方代码淹没。
     */
    @Test
    void shouldSkipCommonDependencyDirectoriesWhenGrepping(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("src"));
        Files.createDirectories(tempDir.resolve("node_modules/pkg"));
        Files.writeString(tempDir.resolve("src/App.java"), "class App { String marker = \"targetSymbol\"; }\n");
        Files.writeString(tempDir.resolve("node_modules/pkg/Generated.java"), "class Generated { String marker = \"targetSymbol\"; }\n");
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("grep_code", "{\"pattern\":\"targetSymbol\",\"max_results\":10}");

        assertTrue(result.contains("src/App.java:1"));
        assertTrue(!result.contains("node_modules"));
    }

    /**
     * 单文件命中数达到 head_limit 时截断，并明确暴露 partial 状态与原因。
     * 同时要给出 suggested_reads，把下一步该读哪个文件的哪一段直接算好给模型。
     */
    @Test
    void shouldExposePartialWhenGrepReachesHeadLimit(@TempDir Path tempDir) throws Exception {
        String previous = System.getProperty("paicli.search.disable.rg");
        System.setProperty("paicli.search.disable.rg", "true");
        try {
            Files.writeString(tempDir.resolve("Many.java"), String.join("\n",
                    "class Many {",
                    "  String first = \"needle\";",
                    "  String second = \"needle\";",
                    "}"));
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(tempDir.toString());

            String result = registry.executeTool("grep_code",
                    "{\"pattern\":\"needle\",\"head_limit\":1,\"max_results\":10}");

            assertTrue(result.contains("Many.java:2"));
            assertTrue(!result.contains("Many.java:3"));
            assertTrue(result.contains("partial: true"));
            assertTrue(result.contains("head_limit=1"));
            assertTrue(result.contains("suggested_reads"));
            assertTrue(result.contains("read_file {\"path\":\"Many.java\""));
        } finally {
            restoreSystemProperty("paicli.search.disable.rg", previous);
        }
    }

    /**
     * 输出字符数达到 max_chars 时截断并标注 partial。
     * 三层预算里的最后一层：即便命中数没超，文本量也不能撑爆上下文。
     */
    @Test
    void shouldExposePartialWhenGrepResultReachesCharacterBudget(@TempDir Path tempDir) throws Exception {
        String previous = System.getProperty("paicli.search.disable.rg");
        System.setProperty("paicli.search.disable.rg", "true");
        try {
            String longNeedleLine = "needle " + "x".repeat(1200);
            Files.writeString(tempDir.resolve("Budget.java"), String.join("\n",
                    "class Budget {",
                    "  String first = \"" + longNeedleLine + "\";",
                    "  String second = \"" + longNeedleLine + "\";",
                    "}"));
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(tempDir.toString());

            String result = registry.executeTool("grep_code",
                    "{\"pattern\":\"needle\",\"max_results\":10,\"max_chars\":1000}");

            assertTrue(result.contains("Budget.java:2"));
            assertTrue(result.contains("partial: true"));
            assertTrue(result.contains("max_chars=1000"));
        } finally {
            restoreSystemProperty("paicli.search.disable.rg", previous);
        }
    }

    /**
     * 长时间不返回的命令会超时中止，不会把整个 Agent 挂死。
     */
    @Test
    void shouldTimeoutLongRunningCommandWithoutHanging(@TempDir Path tempDir) {
        ToolRegistry registry = new ToolRegistry(1);
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("execute_command", "{\"command\":\"sleep 2\"}");

        assertTrue(result.contains("命令执行超时"));
    }

    /**
     * 特定 Step 模型下，web_search 自动改走内置的 step_search 远程 MCP。
     * 并且 MCP 返回的结果不产生 discoveredUrls —— 非结构化文本不能授信 URL。
     */
    @Test
    void shouldRouteWebSearchThroughStepSearchMcpForStep37Flash() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setCurrentModel("step", "step-3.7-flash");
        registry.registerMcpTool(stepSearchDescriptor("web_search", """
                {
                  "type": "object",
                  "properties": {
                    "query": {"type": "string"},
                    "top_k": {"type": "integer"}
                  }
                }
                """), args -> "step-result:" + args);

        ToolOutput output = registry.executeToolOutput(
                "web_search", "{\"query\":\"Step 3.7 Flash\",\"top_k\":3}");
        String result = output.text();

        assertTrue(result.contains("[StepSearch]"));
        assertTrue(result.contains("step-result"));
        assertTrue(result.contains("\"query\":\"Step 3.7 Flash\""));
        assertTrue(result.contains("\"top_k\":3"));
        assertTrue(output.successful());
        assertTrue(output.discoveredUrls().isEmpty(),
                "unstructured MCP prose must not grant URL provenance");
    }

    /**
     * 内置 web_search 只把结构化结果里的 http(s) URL 发布为已授信。
     * 反例：正文里出现的其它链接会照常显示给模型，但不进 discoveredUrls，后续不能直接抓取。
     */
    @Test
    void builtInWebSearchPublishesOnlyStructuredHttpResultUrls() {
        ToolRegistry registry = new ToolRegistry();
        registry.setSearchProvider(new SearchProvider() {
            @Override
            public String name() {
                return "stub";
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public String unavailableHint() {
                return "";
            }

            @Override
            public List<SearchResult> search(String query, int topK) {
                return List.of(
                        SearchResult.of(1, "valid", "https://example.com/article", "snippet mentions https://evil.example"),
                        SearchResult.of(2, "invalid", "not-a-url", "ignored"));
            }
        });

        ToolOutput output = registry.executeToolOutput(
                "web_search", "{\"query\":\"target\",\"top_k\":5}");

        assertTrue(output.successful());
        assertEquals(List.of("https://example.com/article"), output.discoveredUrls());
        assertTrue(output.text().contains("https://evil.example"),
                "snippet remains readable but is not promoted to URL metadata");
    }

    /**
     * 同一模型下 web_fetch 也走 step_search MCP，参数原样透传。
     */
    @Test
    void shouldRouteWebFetchThroughStepSearchMcpForStep37Flash() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setCurrentModel("step", "step-3.7-flash");
        registry.registerMcpTool(stepSearchDescriptor("web_fetch", """
                {
                  "type": "object",
                  "properties": {
                    "url": {"type": "string"},
                    "max_chars": {"type": "integer"}
                  }
                }
                """), args -> "step-fetch:" + args);

        String result = registry.executeTool("web_fetch",
                "{\"url\":\"https://203.0.113.10/docs/step-search\",\"max_chars\":1200}");

        assertTrue(result.contains("[StepSearch]"));
        assertTrue(result.contains("step-fetch"));
        assertTrue(result.contains("\"url\":\"https://203.0.113.10/docs/step-search\""));
        assertTrue(result.contains("\"max_chars\":1200"));
    }

    /**
     * 旧版 Step 模型不触发这个路由，走默认实现。
     * 路由条件必须精确匹配模型，不能误伤同 provider 的其它模型。
     */
    @Test
    void shouldNotRouteStepSearchForOlderStepModel() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setCurrentModel("step", "step-3.5-flash");
        registry.registerMcpTool(stepSearchDescriptor("web_search", """
                {"type": "object", "properties": {"query": {"type": "string"}}}
                """), args -> "step-result:" + args);

        String result = registry.executeTool("web_search", "{\"query\":\"Step 3.7 Flash\"}");

        assertFalse(result.contains("step-result"));
    }

    /**
     * 多个工具调用并行执行（实测并发峰值为 2），但结果按原始声明顺序返回。
     * 顺序稳定很关键：模型是按它发出的顺序理解这些结果的。
     */
    @Test
    void shouldExecuteMultipleToolInvocationsInParallelAndKeepResultOrder() {
        CountDownLatch bothStarted = new CountDownLatch(2);
        AtomicInteger current = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        ToolRegistry registry = new ToolRegistry() {
            @Override
            public ToolOutput executeToolOutput(String name, String argumentsJson) {
                int now = current.incrementAndGet();
                peak.updateAndGet(prev -> Math.max(prev, now));
                bothStarted.countDown();
                try {
                    assertTrue(bothStarted.await(5, TimeUnit.SECONDS), "两个工具调用应同时进入执行区");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    current.decrementAndGet();
                }
                return ToolOutput.text("result-" + name);
            }
        };

        List<ToolRegistry.ToolExecutionResult> results = registry.executeTools(List.of(
                new ToolRegistry.ToolInvocation("call_1", "first", "{}"),
                new ToolRegistry.ToolInvocation("call_2", "second", "{}")
        ));

        assertEquals(2, peak.get(), "两个工具调用应并行执行");
        assertEquals("call_1", results.get(0).id());
        assertEquals("result-first", results.get(0).result());
        assertEquals("call_2", results.get(1).id());
        assertEquals("result-second", results.get(1).result());
    }

    /**
     * 批次里只要含浏览器工具，整批就退化成串行，并保持声明顺序。
     * 浏览器是独占资源，并发操作会互相踩踏页面状态。
     */
    @Test
    void shouldExecuteBrowserContainingBatchSequentiallyInDeclaredOrder() {
        CountDownLatch laterCallEntered = new CountDownLatch(1);
        AtomicInteger current = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<String> executionOrder = java.util.Collections.synchronizedList(new ArrayList<>());
        ToolRegistry registry = new ToolRegistry() {
            @Override
            public ToolOutput executeToolOutput(String name, String argumentsJson) {
                int now = current.incrementAndGet();
                peak.updateAndGet(previous -> Math.max(previous, now));
                executionOrder.add(name);
                try {
                    if ("mcp__chrome-devtools__new_page".equals(name)) {
                        laterCallEntered.await(300, TimeUnit.MILLISECONDS);
                    } else {
                        laterCallEntered.countDown();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    current.decrementAndGet();
                }
                return ToolOutput.text("result-" + name);
            }
        };

        List<ToolRegistry.ToolExecutionResult> results = registry.executeTools(List.of(
                new ToolRegistry.ToolInvocation(
                        "browser", "mcp__chrome-devtools__new_page", "{}"),
                new ToolRegistry.ToolInvocation("local", "read_file", "{}")
        ));

        assertEquals(1, peak.get(), "含浏览器工具的整个批次应串行执行");
        assertEquals(List.of("mcp__chrome-devtools__new_page", "read_file"), executionOrder);
        assertEquals(List.of("browser", "local"), results.stream()
                .map(ToolRegistry.ToolExecutionResult::id)
                .toList());
    }

    private static McpToolDescriptor stepSearchDescriptor(String name, String schema) throws Exception {
        JsonNode inputSchema = MAPPER.readTree(schema);
        return new McpToolDescriptor(
                "step_search",
                name,
                "mcp__step_search__" + name,
                "StepSearch " + name,
                inputSchema);
    }

    /**
     * 批次超时时慢工具被取消并标记 timedOut，同批的快工具结果照常返回。
     * 一个工具卡住不能拖垮整批。
     */
    @Test
    void shouldCancelToolInvocationWhenBatchTimeoutIsReached() {
        ToolRegistry registry = new ToolRegistry(1, 1) {
            @Override
            public ToolOutput executeToolOutput(String name, String argumentsJson) {
                if ("slow".equals(name)) {
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return ToolOutput.text("result-" + name);
            }
        };

        List<ToolRegistry.ToolExecutionResult> results = registry.executeTools(List.of(
                new ToolRegistry.ToolInvocation("call_1", "slow", "{}"),
                new ToolRegistry.ToolInvocation("call_2", "fast", "{}")
        ));

        assertTrue(results.get(0).timedOut());
        assertTrue(results.get(0).result().contains("工具执行超时"));
        assertEquals("result-fast", results.get(1).result());
    }

    /**
     * browser_connect / status / disconnect 三个工具都转调注入的 connector。
     * 便于在没有真实 Chrome 的环境里测试与替换实现。
     */
    @Test
    void browserConnectToolUsesInjectedConnector() {
        ToolRegistry registry = new ToolRegistry();
        registry.setBrowserConnector(new BrowserConnector() {
            @Override
            public String status() {
                return "status-ok";
            }

            @Override
            public String connectDefault() {
                return "connected";
            }

            @Override
            public String disconnect() {
                return "disconnected";
            }
        });

        assertEquals("connected", registry.executeTool("browser_connect", "{}"));
        assertEquals("status-ok", registry.executeTool("browser_status", "{}"));
        assertEquals("disconnected", registry.executeTool("browser_disconnect", "{}"));
    }

    /**
     * save_memory 工具把事实交给注入的 saver，并回显保存成功。
     */
    @Test
    void saveMemoryToolUsesInjectedMemorySaver() {
        ToolRegistry registry = new ToolRegistry();
        List<String> saved = new ArrayList<>();
        registry.setMemorySaver(saved::add);

        String result = registry.executeTool("save_memory", "{\"fact\":\"访问 yuque.com 时复用登录态\"}");

        assertEquals(List.of("访问 yuque.com 时复用登录态"), saved);
        assertTrue(result.contains("已保存到长期记忆"));
    }

    /**
     * save_memory 的 scope 参数要传给 saver，并在回显里标明作用域。
     * 项目级与全局级记忆必须分开，否则跨项目串味。
     */
    @Test
    void saveMemoryToolPassesScopeToScopedSaver() {
        ToolRegistry registry = new ToolRegistry();
        List<String> saved = new ArrayList<>();
        registry.setScopedMemorySaver((fact, scope) -> saved.add(scope + ":" + fact));

        String result = registry.executeTool("save_memory", "{\"fact\":\"默认用中文回答\",\"scope\":\"global\"}");

        assertEquals(List.of("global:默认用中文回答"), saved);
        assertTrue(result.contains("长期记忆(global)"));
    }

    /**
     * replaces 原样交给写入器，写入器的结果（更新了哪条、没保存的原因）原样回给模型；
     * 没给的 scope / type 传 null，冲突更新时才能沿用旧条目的。
     */
    @Test
    void saveMemoryToolPassesReplacesAndReturnsWriterResult() {
        ToolRegistry registry = new ToolRegistry();
        List<String> calls = new ArrayList<>();
        registry.setMemoryWriter((fact, scope, summary, type, replaces) -> {
            calls.add(fact + "|" + scope + "|" + type + "|" + replaces);
            return "♻️ 已更新长期记忆(project) `fact-old`: " + fact;
        });

        String result = registry.executeTool("save_memory",
                "{\"fact\":\"项目改用 Java 21\",\"replaces\":\" fact-old \"}");

        assertEquals(List.of("项目改用 Java 21|null|null|fact-old"), calls);
        assertEquals("♻️ 已更新长期记忆(project) `fact-old`: 项目改用 Java 21", result);
    }

    private static void restoreSystemProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
    /**
     * spawn_agent 只在派生器注入后才注册。模型看不见的工具不会被想起来调用，
     * 不需要在提示词里解释"这个工具当前不可用"。
     */
    @Test
    void spawnAgentToolAppearsOnlyAfterSpawnerIsInjected() {
        ToolRegistry registry = new ToolRegistry();
        assertFalse(toolNames(registry).contains(ToolRegistry.SPAWN_AGENT_TOOL),
                "未注入派生器时不应暴露 spawn_agent");

        registry.setSubAgentSpawner(task -> "摘要: " + task);
        assertTrue(toolNames(registry).contains(ToolRegistry.SPAWN_AGENT_TOOL));
        assertEquals("摘要: 记忆存在哪",
                registry.executeTool(ToolRegistry.SPAWN_AGENT_TOOL, "{\"task\":\"记忆存在哪\"}"));

        registry.setSubAgentSpawner(null);
        assertFalse(toolNames(registry).contains(ToolRegistry.SPAWN_AGENT_TOOL),
                "撤销注入后应重新隐藏");
    }

    /**
     * 子 Agent 抛异常时转成给模型看的文本，不把异常冒泡穿透 ReAct 循环。
     */
    @Test
    void spawnAgentTurnsFailuresIntoToolText() {
        ToolRegistry registry = new ToolRegistry();
        registry.setSubAgentSpawner(task -> {
            throw new IllegalStateException("模型没配好");
        });

        String blank = registry.executeTool(ToolRegistry.SPAWN_AGENT_TOOL, "{\"task\":\"  \"}");
        assertTrue(blank.contains("task 不能为空"), blank);

        String failed = registry.executeTool(ToolRegistry.SPAWN_AGENT_TOOL, "{\"task\":\"查点东西\"}");
        assertTrue(failed.startsWith("spawn_agent 失败"), failed);
        assertTrue(failed.contains("模型没配好"), failed);
    }

    /**
     * recall_memory 与 spawn_agent 同一套路：读取器注入后才注册。
     */
    @Test
    void recallMemoryToolAppearsOnlyAfterRecallerIsInjected() {
        ToolRegistry registry = new ToolRegistry();
        assertFalse(toolNames(registry).contains(ToolRegistry.RECALL_MEMORY_TOOL),
                "未注入读取器时不应暴露 recall_memory");

        registry.setMemoryRecaller(ToolRegistry.MemoryRecaller.of(
                ids -> "按 id: " + String.join("|", ids),
                query -> "按关键词: " + query));
        assertTrue(toolNames(registry).contains(ToolRegistry.RECALL_MEMORY_TOOL));

        registry.setMemoryRecaller(null);
        assertFalse(toolNames(registry).contains(ToolRegistry.RECALL_MEMORY_TOOL),
                "撤销注入后应重新隐藏");
    }

    /**
     * ids 支持逗号分隔并去掉空白，模型照抄索引时容易带上多余空格。
     */
    @Test
    void recallMemoryParsesCommaSeparatedIds() {
        ToolRegistry registry = new ToolRegistry();
        registry.setMemoryRecaller(ToolRegistry.MemoryRecaller.of(
                ids -> "按 id: " + String.join("|", ids),
                query -> "按关键词: " + query));

        String result = registry.executeTool(ToolRegistry.RECALL_MEMORY_TOOL,
                "{\"ids\":\"fact-a, fact-b ,, fact-c\"}");
        assertEquals("按 id: fact-a|fact-b|fact-c", result);
    }

    /**
     * id 全没命中且带了 query 时回落到关键词搜索：模型可能抄错 id，
     * 直接失败会让它以为记忆不存在。
     */
    @Test
    void recallMemoryFallsBackToQueryWhenIdsMissAndQueryGiven() {
        ToolRegistry registry = new ToolRegistry();
        registry.setMemoryRecaller(ToolRegistry.MemoryRecaller.of(
                ids -> "", query -> "按关键词: " + query));

        String result = registry.executeTool(ToolRegistry.RECALL_MEMORY_TOOL,
                "{\"ids\":\"fact-nope\",\"query\":\"部署\"}");
        assertEquals("按关键词: 部署", result);
    }

    /**
     * 只给 ids 且没命中时明确说找不到，不要静默返回空串。
     */
    @Test
    void recallMemoryReportsMissWhenOnlyIdsGiven() {
        ToolRegistry registry = new ToolRegistry();
        registry.setMemoryRecaller(ToolRegistry.MemoryRecaller.of(ids -> "", query -> ""));

        String result = registry.executeTool(ToolRegistry.RECALL_MEMORY_TOOL,
                "{\"ids\":\"fact-nope\"}");
        assertTrue(result.contains("未找到"), result);
    }

    /**
     * 两个参数都不给要报错，不能当成"取全部"。
     */
    @Test
    void recallMemoryRequiresAtLeastOneArgument() {
        ToolRegistry registry = new ToolRegistry();
        registry.setMemoryRecaller(ToolRegistry.MemoryRecaller.of(ids -> "x", query -> "y"));

        String result = registry.executeTool(ToolRegistry.RECALL_MEMORY_TOOL, "{}");
        assertTrue(result.contains("至少提供一个"), result);
    }

    private static java.util.List<String> toolNames(ToolRegistry registry) {
        return registry.getToolDefinitions().stream()
                .map(com.paicli.llm.LlmClient.Tool::name)
                .toList();
    }


    /**
     * 不带 offset/limit 也必须受上限约束。
     *
     * <p>改之前这条分支走 {@code Files.readString(file)} 直接返回整个文件——
     * MAX_READ_FILE_LINES 只在带参分支生效，而模型绝大多数读取都不带参数。
     * 「不要整段读大文件」当时只是提示词里的自觉约定，没有代码拦得住。</p>
     */
    @org.junit.jupiter.api.Test
    void unrangedReadIsStillLineLimited(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir)
            throws Exception {
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 3_000; i++) {
            big.append("line ").append(i).append('\n');
        }
        java.nio.file.Files.writeString(tempDir.resolve("Big.java"), big.toString());
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("read_file", "{\"path\":\"Big.java\"}");

        assertTrue(result.contains("lines 1-2000 of 3000"), result.substring(0, Math.min(200, result.length())));
        assertTrue(result.contains("可用 offset=2001 继续读取"), "要给出续读提示");
        assertFalse(result.contains("line 2001"), "不能越过行数上限");
    }

    /**
     * 行数上限管不住单行极长的文件，字符预算是第二道。
     * 压缩后的 JS、base64、单行 JSON 都是这个形状——几十行就能撑爆上下文。
     */
    @org.junit.jupiter.api.Test
    void veryLongLinesAreCappedByCharBudget(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir)
            throws Exception {
        StringBuilder wide = new StringBuilder();
        for (int i = 0; i < 50; i++) {
            wide.append("x".repeat(5_000)).append('\n');   // 50 行 × 5000 字符 = 25 万字符
        }
        java.nio.file.Files.writeString(tempDir.resolve("Min.js"), wide.toString());
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("read_file", "{\"path\":\"Min.js\"}");

        assertTrue(result.length() < 60_000,
                "50 行但 25 万字符，必须被字符预算拦住，实际 " + result.length());
        assertTrue(result.contains("已达字符预算"), result.substring(0, Math.min(200, result.length())));
        // 头部声明的结束行必须是真实渲染到的那一行，不能是行数上限算出来的 to。
        // 写成 "lines 1-50 of 50" 而正文只有 8 行，模型会以为读全了不再续读。
        assertFalse(result.contains("lines 1-50 of 50"),
                "头部不能声称读到了第 50 行: " + result.substring(0, Math.min(120, result.length())));
    }

    /** 单行就超预算时也要至少渲染一行，不能返回空壳。 */
    @org.junit.jupiter.api.Test
    void singleOversizedLineStillRendersOneLine(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir)
            throws Exception {
        java.nio.file.Files.writeString(tempDir.resolve("Huge.json"), "y".repeat(100_000) + "\n");
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("read_file", "{\"path\":\"Huge.json\"}");

        assertTrue(result.contains("yyy"), "至少要渲染出那一行的内容");
    }

    /**
     * 全局兜底：任何工具（含动态注册的 mcp__*）的结果都不能无限进上下文。
     *
     * <p>逐个工具补上限总会漏——mcp 工具是运行时注册的，内容来自外部进程，
     * 没法逐个补，新增工具也会忘。所以在 executeToolOutput 的统一出口兜一道。</p>
     */
    @org.junit.jupiter.api.Test
    void anyToolResultIsCappedByGlobalBudget(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        // 用 MCP 注册一个故意返回超大结果的工具，模拟失控的外部 server
        com.fasterxml.jackson.databind.node.ObjectNode schema =
                new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties");
        registry.registerMcpTool(
                new com.paicli.mcp.protocol.McpToolDescriptor(
                        "runaway", "dump", "mcp__runaway__dump", "returns way too much", schema),
                a -> "z".repeat(500_000));

        String result = registry.executeTool("mcp__runaway__dump", "{}");

        assertTrue(result.length() < 100_000,
                "50 万字符的外部结果必须被兜底截断，实际 " + result.length());
        assertTrue(result.contains("已截断"), "要告诉模型被截断了");
        assertTrue(result.contains("不要把这份结果当作完整内容"),
                "截断提示必须写给模型看，否则它会把截断结果当成全部");
    }

    /** list_dir 的条数上限：目录大小完全由磁盘决定，不能没有上限。 */
    @org.junit.jupiter.api.Test
    void listDirIsCappedByEntryCount(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir)
            throws Exception {
        java.nio.file.Path many = tempDir.resolve("many");
        java.nio.file.Files.createDirectories(many);
        for (int i = 0; i < 500; i++) {
            java.nio.file.Files.writeString(many.resolve(String.format("f%04d.txt", i)), "x");
        }
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        String result = registry.executeTool("list_dir", "{\"path\":\"many\"}");

        assertTrue(result.contains("共 500 条，已截断到前 300 条"), "要给出总数和截断提示");
        assertFalse(result.contains("f0400.txt"), "不能越过条数上限");
        // 排序保证截断结果稳定：每次都返回前 300 个，而不是文件系统的随机顺序
        assertTrue(result.contains("f0000.txt") && result.contains("f0299.txt"),
                "截断应取排序后的前 N 条，结果要可复现");
    }
}

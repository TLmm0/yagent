package com.paicli.mcp.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class McpConfigLoaderTest {

    /**
     * 项目级 mcp.json 按 server 名覆盖用户级配置。
     */
    @Test
    void projectConfigOverridesUserConfig(@TempDir Path tempDir) throws Exception {
        Path user = tempDir.resolve("user-mcp.json");
        Path project = tempDir.resolve("project-mcp.json");
        Files.writeString(user, """
                {"mcpServers":{"git":{"command":"uvx","args":["old"]}}}
                """);
        Files.writeString(project, """
                {"mcpServers":{"git":{"command":"uvx","args":["mcp-server-git","--repository","${PROJECT_DIR}"]}}}
                """);

        McpConfigLoader loader = new McpConfigLoader(user, project, tempDir);
        Map<String, McpServerConfig> configs = loader.load();

        // 项目级配置覆盖用户级
        assertEquals("mcp-server-git", configs.get("git").getArgs().get(0));
        // load 不展开 ${VAR}：展开延迟到 prepare()，单 server 错误才能被隔离
        assertEquals("${PROJECT_DIR}", configs.get("git").getArgs().get(2));
    }

    /**
     * 展开 ${PROJECT_DIR} 和 ${HOME} 内置变量。
     */
    @Test
    void prepareExpandsProjectDirAndHomeBuiltins(@TempDir Path tempDir) throws Exception {
        Path user = tempDir.resolve("user-mcp.json");
        Files.writeString(user, """
                {"mcpServers":{"fs":{"command":"npx","args":["-y","server","${PROJECT_DIR}","${HOME}"]}}}
                """);

        McpConfigLoader loader = new McpConfigLoader(user, tempDir.resolve("missing.json"), tempDir);
        Map<String, McpServerConfig> configs = loader.load();
        McpServerConfig fs = configs.get("fs");
        loader.prepare(fs);

        assertEquals(tempDir.toAbsolutePath().normalize().toString(), fs.getArgs().get(2));
        assertEquals(System.getProperty("user.home"), fs.getArgs().get(3));
    }

    /**
     * ${VAR} 可从项目 .env 取值。
     * 让 MCP 配置能引用密钥而不必把密钥写进 mcp.json。
     */
    @Test
    void prepareExpandsVariablesFromProjectDotEnv(@TempDir Path tempDir) throws Exception {
        Path user = tempDir.resolve("user-mcp.json");
        Files.writeString(user, """
                {"mcpServers":{"remote":{"url":"https://example.com","headers":{"Authorization":"Bearer ${LOCAL_TEST_TOKEN}"}}}}
                """);
        Files.writeString(tempDir.resolve(".env"), "LOCAL_TEST_TOKEN=from_dotenv\n");

        McpConfigLoader loader = new McpConfigLoader(user, tempDir.resolve("missing.json"), tempDir);
        Map<String, McpServerConfig> configs = loader.load();
        McpServerConfig remote = configs.get("remote");
        loader.prepare(remote);

        assertEquals("Bearer from_dotenv", remote.getHeaders().get("Authorization"));
    }

    /**
     * 检测到 STEP_API_KEY 时自动内置 step_search 远程 MCP。
     */
    @Test
    void loadAddsBuiltInStepSearchWhenStepApiKeyExistsInProjectDotEnv(@TempDir Path tempDir) throws Exception {
        Path user = tempDir.resolve("user-mcp.json");
        Files.writeString(user, """
                {"mcpServers":{"fs":{"command":"npx","args":["-y","server"]}}}
                """);
        Files.writeString(tempDir.resolve(".env"), "STEP_API_KEY=test-step-key\n");

        McpConfigLoader loader = new McpConfigLoader(user, tempDir.resolve("missing.json"), tempDir);
        Map<String, McpServerConfig> configs = loader.load();

        assertTrue(configs.containsKey("step_search"));
        assertEquals("https://api.stepfun.com/step_plan/v1/mcp/web_search/mcp",
                configs.get("step_search").getUrl());
        assertEquals("Bearer test-step-key", configs.get("step_search").getHeaders().get("Authorization"));
    }

    /**
     * 用户显式配了同名 server 时不被内置配置覆盖。
     * 显式配置优先，自动行为不能悄悄改掉用户的设置。
     */
    @Test
    void loadDoesNotOverrideExplicitStepSearchConfig(@TempDir Path tempDir) throws Exception {
        Path user = tempDir.resolve("user-mcp.json");
        Files.writeString(user, """
                {"mcpServers":{"step_search":{"url":"https://example.com/custom","headers":{"Authorization":"Bearer custom"}}}}
                """);
        Files.writeString(tempDir.resolve(".env"), "STEP_API_KEY=test-step-key\n");

        McpConfigLoader loader = new McpConfigLoader(user, tempDir.resolve("missing.json"), tempDir);
        Map<String, McpServerConfig> configs = loader.load();

        assertEquals("https://example.com/custom", configs.get("step_search").getUrl());
        assertEquals("Bearer custom", configs.get("step_search").getHeaders().get("Authorization"));
    }

    /**
     * 引用了不存在的环境变量时明确拒绝。
     * 静默展开成空串会让 server 带着空 token 启动，错误更难查。
     */
    @Test
    void prepareRejectsMissingEnvironmentVariable(@TempDir Path tempDir) throws Exception {
        Path user = tempDir.resolve("user-mcp.json");
        Files.writeString(user, """
                {"mcpServers":{"remote":{"url":"https://example.com","headers":{"Authorization":"Bearer ${NO_SUCH_PAICLI_TOKEN}"}}}}
                """);

        McpConfigLoader loader = new McpConfigLoader(user, tempDir.resolve("missing.json"), tempDir);
        Map<String, McpServerConfig> configs = loader.load();

        // load 不报错（推迟到 prepare）；prepare 时缺失变量才抛
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> loader.prepare(configs.get("remote")));
        assertTrue(ex.getMessage().contains("NO_SUCH_PAICLI_TOKEN"));
    }

    /**
     * 既没有 command 也没有 url 的配置直接拒绝。
     */
    @Test
    void prepareRejectsConfigMissingBothCommandAndUrl(@TempDir Path tempDir) throws Exception {
        Path user = tempDir.resolve("user-mcp.json");
        Files.writeString(user, """
                {"mcpServers":{"broken":{}}}
                """);

        McpConfigLoader loader = new McpConfigLoader(user, tempDir.resolve("missing.json"), tempDir);
        Map<String, McpServerConfig> configs = loader.load();

        assertThrows(IllegalArgumentException.class, () -> loader.prepare(configs.get("broken")));
    }
}

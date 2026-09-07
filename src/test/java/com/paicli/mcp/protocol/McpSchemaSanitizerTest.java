package com.paicli.mcp.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class McpSchemaSanitizerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 移除模型不支持的 JSON Schema 字段。
     * MCP server 可以写任意合法 schema，但模型侧接受的子集小得多。
     */
    @Test
    void removesUnsupportedJsonSchemaFields() throws Exception {
        JsonNode raw = MAPPER.readTree("""
                {
                  "$schema": "http://json-schema.org/draft-07/schema#",
                  "$id": "tool",
                  "$ref": "#/$defs/X",
                  "type": "object",
                  "properties": {
                    "path": {"type": "string", "$ref": "#/$defs/Path"}
                  }
                }
                """);

        JsonNode cleaned = McpSchemaSanitizer.sanitize(raw);

        assertFalse(cleaned.has("$schema"));
        assertFalse(cleaned.has("$id"));
        assertFalse(cleaned.has("$ref"));
        assertFalse(cleaned.path("properties").path("path").has("$ref"));
    }

    /**
     * anyOf / oneOf 降级成对象描述。
     */
    @Test
    void downgradesAnyOfAndOneOfToObjectDescription() throws Exception {
        JsonNode raw = MAPPER.readTree("""
                {
                  "anyOf": [{"type": "string"}, {"type": "number"}],
                  "description": "value"
                }
                """);

        JsonNode cleaned = McpSchemaSanitizer.sanitize(raw);

        assertEquals("object", cleaned.path("type").asText());
        assertTrue(cleaned.path("description").asText().contains("anyOf options"));
    }

    /**
     * 超长描述截断。
     * 工具 schema 每轮都重发，描述失控会持续吃上下文。
     */
    @Test
    void truncatesLongDescriptions() throws Exception {
        String longText = "x".repeat(1200);
        JsonNode raw = MAPPER.readTree("""
                {"type":"object","description":"%s","properties":{}}
                """.formatted(longText));

        JsonNode cleaned = McpSchemaSanitizer.sanitize(raw);

        assertTrue(cleaned.path("description").asText().endsWith("..."));
        assertTrue(cleaned.path("description").asText().length() < longText.length());
    }
}

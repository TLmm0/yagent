package com.paicli.mcp.protocol;

import com.paicli.tool.ToolOutput;
import com.paicli.image.ImageReferenceParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpCallToolResultTest {

    /**
     * 小图转成 image part。
     */
    @Test
    void smallImageBecomesImagePart() {
        String base64 = "aGVsbG8=";
        McpCallToolResult result = new McpCallToolResult(
                List.of(new McpContent("image", null, base64, "image/png")),
                false);

        ToolOutput output = result.toToolOutput();

        assertTrue(output.hasImageParts(), "小图片应进入 imageParts");
        assertEquals(1, output.imageParts().size());
        assertEquals(base64, output.imageParts().get(0).imageBase64());
        assertTrue(output.text().contains("base64Length=" + base64.length()));
        assertFalse(output.text().contains("超过"));
    }

    /**
     * 超大图退化成纯文本描述。
     * 超限的图片直接发出去会让整轮请求失败。
     */
    @Test
    void oversizedImageFallsBackToTextOnly() {
        int approxBytes = (int) (ImageReferenceParser.MAX_IMAGE_BYTES + 1024);
        int base64Length = (approxBytes * 4 / 3) + 4;
        StringBuilder sb = new StringBuilder(base64Length);
        for (int i = 0; i < base64Length; i++) {
            sb.append('A');
        }

        McpCallToolResult result = new McpCallToolResult(
                List.of(new McpContent("image", null, sb.toString(), "image/png")),
                false);

        ToolOutput output = result.toToolOutput();

        assertFalse(output.hasImageParts(), "超过上限的图片不应进入 imageParts");
        assertTrue(output.text().contains("超过"));
        assertTrue(output.text().contains("take_snapshot"));
    }

    /**
     * 图片数据为空时只保留兜底文本。
     */
    @Test
    void emptyImageDataKeepsFallbackOnly() {
        McpCallToolResult result = new McpCallToolResult(
                List.of(new McpContent("image", null, "", "image/png")),
                false);

        ToolOutput output = result.toToolOutput();

        assertFalse(output.hasImageParts());
        assertTrue(output.text().contains("base64Length=0"));
    }

    /**
     * 错误结果被标记为不成功，而不是当成正常内容。
     */
    @Test
    void errorResultIsTypedAsUnsuccessful() {
        ToolOutput output = new McpCallToolResult(
                List.of(new McpContent("text", "failure", null, null)),
                true).toToolOutput();

        assertFalse(output.successful());
        assertTrue(output.discoveredUrls().isEmpty());
    }
}

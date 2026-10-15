package com.paicli.hitl;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ApprovalPolicyTest {

    /**
     * 写文件属于危险操作，必须走人工审批。
     */
    @Test
    void writeFileRequiresApproval() {
        assertTrue(ApprovalPolicy.requiresApproval("write_file"));
    }

    /**
     * 执行 Shell 命令属于危险操作，必须走人工审批。
     */
    @Test
    void executeCommandRequiresApproval() {
        assertTrue(ApprovalPolicy.requiresApproval("execute_command"));
    }

    /**
     * 创建项目会批量写盘，必须走人工审批。
     */
    @Test
    void createProjectRequiresApproval() {
        assertTrue(ApprovalPolicy.requiresApproval("create_project"));
    }

    /**
     * 读文件无副作用，不需要审批。
     */
    @Test
    void readFileDoesNotRequireApproval() {
        assertFalse(ApprovalPolicy.requiresApproval("read_file"));
    }

    /**
     * 列目录无副作用，不需要审批。
     */
    @Test
    void listDirDoesNotRequireApproval() {
        assertFalse(ApprovalPolicy.requiresApproval("list_dir"));
    }

    /**
     * 确定性代码搜索（glob_files / grep_code）无副作用，不需要审批。
     */
    @Test
    void deterministicCodeSearchDoesNotRequireApproval() {
        assertFalse(ApprovalPolicy.requiresApproval("glob_files"));
        assertFalse(ApprovalPolicy.requiresApproval("grep_code"));
    }

    /**
     * 不在危险名单里的工具默认放行。
     * 注意这里是白名单式的反向策略：只有显式登记为危险的才拦。
     */
    @Test
    void unknownToolDoesNotRequireApproval() {
        assertFalse(ApprovalPolicy.requiresApproval("unknown_tool"));
    }

    /**
     * 所有 mcp__ 前缀的外部工具一律需要审批，并能解析出 server 名。
     * MCP 工具来自第三方，行为不可预判，默认按危险处理。
     */
    @Test
    void mcpToolRequiresApproval() {
        assertTrue(ApprovalPolicy.requiresApproval("mcp__filesystem__read_file"));
        assertEquals("filesystem", ApprovalPolicy.mcpServerName("mcp__filesystem__read_file"));
    }

    /**
     * execute_command 的危险等级是高危。
     */
    @Test
    void executeCommandIsHighDanger() {
        assertEquals("🔴 高危", ApprovalPolicy.getDangerLevel("execute_command"));
    }

    /**
     * write_file 的危险等级是中危。
     */
    @Test
    void writeFileIsMediumDanger() {
        assertEquals("🟡 中危", ApprovalPolicy.getDangerLevel("write_file"));
    }

    /**
     * create_project 的危险等级是中危。
     */
    @Test
    void createProjectIsMediumDanger() {
        assertEquals("🟡 中危", ApprovalPolicy.getDangerLevel("create_project"));
    }

    /**
     * 只读工具的危险等级是安全。
     */
    @Test
    void unknownToolIsSafe() {
        assertEquals("🟢 安全", ApprovalPolicy.getDangerLevel("read_file"));
    }

    /**
     * MCP 工具有独立的危险等级标识，风险描述里要点明是 MCP。
     */
    @Test
    void mcpToolHasMcpDangerLevel() {
        assertEquals("🟡 MCP", ApprovalPolicy.getDangerLevel("mcp__demo__tool"));
        assertTrue(ApprovalPolicy.getRiskDescription("mcp__demo__tool").contains("MCP"));
    }

    /**
     * 危险工具集合的完整内容与数量：write_file / edit_file / execute_command / create_project / revert_turn /
     * browser_connect 六个。数量断言是有意的：新增危险工具必须同步更新这里，避免漏登记。
     */
    @Test
    void getDangerousToolsContainsAllThree() {
        Set<String> tools = ApprovalPolicy.getDangerousTools();
        assertTrue(tools.contains("write_file"));
        assertTrue(tools.contains("edit_file"));
        assertTrue(tools.contains("execute_command"));
        assertTrue(tools.contains("create_project"));
        assertTrue(tools.contains("revert_turn"));
        assertTrue(tools.contains("browser_connect"));
        assertEquals(6, tools.size());
    }

    /**
     * 每个危险工具都得有非空的风险描述 —— 审批面板要靠它告诉用户在批什么。
     */
    @Test
    void riskDescriptionNotBlankForDangerousTools() {
        assertFalse(ApprovalPolicy.getRiskDescription("write_file").isBlank());
        assertFalse(ApprovalPolicy.getRiskDescription("edit_file").isBlank());
        assertFalse(ApprovalPolicy.getRiskDescription("execute_command").isBlank());
        assertFalse(ApprovalPolicy.getRiskDescription("create_project").isBlank());
        assertFalse(ApprovalPolicy.getRiskDescription("revert_turn").isBlank());
    }

    /**
     * mcp__ 前缀识别。
     */
    @Test
    void isMcpToolRecognizesPrefix() {
        assertTrue(ApprovalPolicy.isMcpTool("mcp__filesystem__read_file"));
        assertTrue(ApprovalPolicy.isMcpTool("mcp__a__b"));
    }

    /**
     * 非 MCP 名称的各种边界：null、空串、普通工具名、单下划线。
     * 并且前缀大小写敏感：MCP__ 不算，避免大小写变形绕过审批。
     */
    @Test
    void isMcpToolRejectsNonMcpNames() {
        assertFalse(ApprovalPolicy.isMcpTool(null));
        assertFalse(ApprovalPolicy.isMcpTool(""));
        assertFalse(ApprovalPolicy.isMcpTool("read_file"));
        assertFalse(ApprovalPolicy.isMcpTool("MCP__server__tool"), "前缀大小写敏感，仅小写 mcp__ 才识别");
        assertFalse(ApprovalPolicy.isMcpTool("mcp_singleunderscore"));
    }

    /**
     * 非 MCP 工具取 server 名返回 null，不抛异常。
     */
    @Test
    void mcpServerNameReturnsNullForNonMcpTool() {
        assertNull(ApprovalPolicy.mcpServerName(null));
        assertNull(ApprovalPolicy.mcpServerName("read_file"));
        assertNull(ApprovalPolicy.mcpServerName("write_file"));
    }

    /**
     * 从 mcp__{server}__{tool} 里取出 server 段。
     * 边界：工具名内部还能再含 __，server 只取第一段。
     */
    @Test
    void mcpServerNameExtractsServerSegment() {
        assertEquals("filesystem", ApprovalPolicy.mcpServerName("mcp__filesystem__read_file"));
        assertEquals("git", ApprovalPolicy.mcpServerName("mcp__git__status"));
        // 工具名内可以再含 __，server 名只取第一段
        assertEquals("server", ApprovalPolicy.mcpServerName("mcp__server__tool__with__underscores"));
    }

    /**
     * MCP 工具虽然需要审批，但不能混进 DANGEROUS_TOOLS 集合。
     * 两者是不同维度：前者按前缀动态判定，后者是固定的内置名单。
     */
    @Test
    void mcpToolStaysOutsideOfBuiltinDangerousTools() {
        // mcp__ 前缀不应污染 DANGEROUS_TOOLS 集合本身（保证 set 含义清晰）
        assertEquals(6, ApprovalPolicy.getDangerousTools().size());
        assertFalse(ApprovalPolicy.getDangerousTools().contains("mcp__demo__tool"));
    }
}

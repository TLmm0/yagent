package com.paicli.hitl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ApprovalResultTest {

    /**
     * approve 的语义位正确。
     */
    @Test
    void approveIsApproved() {
        ApprovalResult result = ApprovalResult.approve();
        assertTrue(result.isApproved());
        assertFalse(result.isRejected());
        assertFalse(result.isSkipped());
        assertFalse(result.isApprovedAll());
        assertEquals(ApprovalResult.Decision.APPROVED, result.decision());
    }

    /**
     * approveAll 既算已批准也算全部放行。
     */
    @Test
    void approveAllIsApprovedAndApprovedAll() {
        ApprovalResult result = ApprovalResult.approveAll();
        assertTrue(result.isApproved());
        assertTrue(result.isApprovedAll());
        assertTrue(result.isApprovedAllForTool());
        assertFalse(result.isApprovedAllForServer());
        assertFalse(result.isRejected());
        assertFalse(result.isSkipped());
    }

    /**
     * server 级放行只在 server 维度成立，不等于工具级全部放行。
     */
    @Test
    void approveAllByServerIsApprovedForServerOnly() {
        ApprovalResult result = ApprovalResult.approveAllByServer();
        assertTrue(result.isApproved());
        assertFalse(result.isApprovedAll());
        assertFalse(result.isApprovedAllForTool());
        assertTrue(result.isApprovedAllForServer());
        assertEquals(ApprovalResult.Decision.APPROVED_ALL_BY_SERVER, result.decision());
    }

    /**
     * reject 的语义位正确。
     */
    @Test
    void rejectIsRejected() {
        ApprovalResult result = ApprovalResult.reject("太危险");
        assertTrue(result.isRejected());
        assertFalse(result.isApproved());
        assertFalse(result.isSkipped());
        assertEquals("太危险", result.reason());
    }

    /**
     * skip 的语义位正确（跳过不等于失败）。
     */
    @Test
    void skipIsSkipped() {
        ApprovalResult result = ApprovalResult.skip();
        assertTrue(result.isSkipped());
        assertFalse(result.isApproved());
        assertFalse(result.isRejected());
    }

    /**
     * modify 算已批准，并携带修改后的参数。
     */
    @Test
    void modifyIsApprovedWithModifiedArgs() {
        ApprovalResult result = ApprovalResult.modify("{\"command\": \"ls\"}");
        assertTrue(result.isApproved());
        assertFalse(result.isRejected());
        assertEquals("{\"command\": \"ls\"}", result.modifiedArguments());
    }

    /**
     * 修改后取到的是新参数。
     */
    @Test
    void effectiveArgumentsReturnsModifiedWhenModified() {
        ApprovalResult result = ApprovalResult.modify("{\"path\": \"/tmp/safe.txt\"}");
        assertEquals("{\"path\": \"/tmp/safe.txt\"}",
                result.effectiveArguments("{\"path\": \"/etc/passwd\"}"));
    }

    /**
     * 普通批准取到原始参数。
     */
    @Test
    void effectiveArgumentsReturnsOriginalWhenApproved() {
        ApprovalResult result = ApprovalResult.approve();
        String original = "{\"command\": \"ls\"}";
        assertEquals(original, result.effectiveArguments(original));
    }

    /**
     * 全部放行取到原始参数。
     */
    @Test
    void effectiveArgumentsReturnsOriginalWhenApprovedAll() {
        ApprovalResult result = ApprovalResult.approveAll();
        String original = "{\"path\": \"pom.xml\", \"content\": \"...\"}";
        assertEquals(original, result.effectiveArguments(original));
    }

    /**
     * server 级放行取到原始参数。
     */
    @Test
    void effectiveArgumentsReturnsOriginalWhenApprovedAllByServer() {
        ApprovalResult result = ApprovalResult.approveAllByServer();
        String original = "{\"url\": \"https://example.com\"}";
        assertEquals(original, result.effectiveArguments(original));
    }

    /**
     * 拒绝理由允许为 null。
     */
    @Test
    void rejectWithNullReasonIsAllowed() {
        ApprovalResult result = ApprovalResult.reject(null);
        assertTrue(result.isRejected());
        assertNull(result.reason());
    }
}

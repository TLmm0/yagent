package com.paicli.wechat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WechatCommandParserTest {
    /**
     * 控制类命令直通处理，不进任务队列。
     * 比如查状态、取消 —— 排队会让它们失去意义。
     */
    @Test
    void parsesBypassControlCommands() {
        WechatCommandParser.Command stop = WechatCommandParser.parse("/stop");
        assertEquals(WechatCommandParser.Type.STOP, stop.type());
        assertTrue(stop.bypassQueue());

        WechatCommandParser.Command status = WechatCommandParser.parse("/status");
        assertEquals(WechatCommandParser.Type.STATUS, status.type());
        assertTrue(status.bypassQueue());
    }

    /**
     * 业务类命令进队列排队执行。
     */
    @Test
    void parsesQueuedBusinessCommands() {
        WechatCommandParser.Command compact = WechatCommandParser.parse("/compact");
        assertEquals(WechatCommandParser.Type.COMPACT, compact.type());
        assertFalse(compact.bypassQueue());
    }

    /**
     * 未知斜杠命令拒绝。
     */
    @Test
    void rejectsUnknownSlashCommands() {
        WechatCommandParser.Command command = WechatCommandParser.parse("/mcp restart chrome-devtools");
        assertEquals(WechatCommandParser.Type.UNKNOWN, command.type());
        assertTrue(command.bypassQueue());
    }
}

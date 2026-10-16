package com.paicli.cli;

import org.junit.jupiter.api.Test;

import static com.paicli.cli.TerminalInput.InterruptAction.ARM_EXIT;
import static com.paicli.cli.TerminalInput.InterruptAction.CLEAR_INPUT;
import static com.paicli.cli.TerminalInput.InterruptAction.EXIT;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 提示符处 Ctrl+C 的连击退出判定。
 *
 * <p>改之前这里是 {@code catch (UserInterruptException e) { continue; }}——Ctrl+C 被直接吃掉，
 * 只有 Ctrl+D 能退出，而绝大多数人不知道。</p>
 *
 * <p>没做成「一按就退」是有意的：Ctrl+C 的肌肉记忆是「取消我正在做的事」，
 * 在 Agent CLI 里一下杀掉会连带丢整段 conversationHistory。误触比多按一次贵得多。</p>
 */
class MainInterruptExitTest {

    /** 空输入下第一次只提示，不退出。 */
    @Test
    void firstInterruptOnEmptyPromptOnlyArms() {
        assertEquals(ARM_EXIT, TerminalInput.classifyInterrupt("", false));
        assertEquals(ARM_EXIT, TerminalInput.classifyInterrupt(null, false));
        assertEquals(ARM_EXIT, TerminalInput.classifyInterrupt("   ", false),
                "纯空白等同于空输入");
    }

    /** 连续第二次才退出。 */
    @Test
    void secondConsecutiveInterruptExits() {
        assertEquals(EXIT, TerminalInput.classifyInterrupt("", true));
        assertEquals(EXIT, TerminalInput.classifyInterrupt(null, true));
    }

    /**
     * 缓冲区里有字时，Ctrl+C 是「清掉这行重打」，不该计入退出连击。
     * 否则「打了半行 → Ctrl+C 清空 → Ctrl+C」会直接退出，属于误杀。
     */
    @Test
    void interruptWithPendingInputClearsInsteadOfArming() {
        assertEquals(CLEAR_INPUT, TerminalInput.classifyInterrupt("写一半的命令", false));
        assertEquals(CLEAR_INPUT, TerminalInput.classifyInterrupt("写一半的命令", true),
                "已经 armed 也要被非空输入打断，不能顺势退出");
    }
}

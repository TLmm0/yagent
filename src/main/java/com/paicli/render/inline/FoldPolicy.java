package com.paicli.render.inline;

/**
 * 决定一段内容值不值得折叠。
 *
 * <p>改之前代码块和工具调用是<b>无条件折叠</b>的——三行的代码块也会被压成一行
 * {@code ⏵ code: java (3 行, ctrl+o to expand)}。这比直接显示还占地方（折叠头本身就是一行），
 * 却要求用户多按一次键才能看到内容，是纯粹的负收益。</p>
 *
 * <p>折叠的价值只在内容长到会把上文冲出屏幕时才成立，所以判据是行数。</p>
 */
public final class FoldPolicy {

    /**
     * 超过这个行数才折叠。
     *
     * <p>取 200 是用户的明确要求，含义是「折叠只用来兜底真正失控的输出」——
     * 几十行的代码块、几十行的工具结果都直接铺开，翻屏比按 ctrl+o 便宜。
     * 只有上千行的文件 dump、超长命令输出这种会把整段对话冲掉的，才值得折。</p>
     *
     * <p>之前是 10（按终端高度定的），实际用下来仍然折得过于频繁。</p>
     */
    public static final int DEFAULT_MIN_FOLD_LINES = 200;

    public static final String PROPERTY = "paicli.inline.fold.min.lines";
    public static final String ENV = "PAICLI_INLINE_FOLD_MIN_LINES";

    private FoldPolicy() {
    }

    /**
     * @return 行数阈值。配 {@code 0} 表示一律折叠（旧行为），配一个很大的数表示永不折叠。
     */
    public static int minFoldLines() {
        String configured = System.getProperty(PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(ENV);
        }
        if (configured == null || configured.isBlank()) {
            return DEFAULT_MIN_FOLD_LINES;
        }
        try {
            int value = Integer.parseInt(configured.trim());
            return Math.max(0, value);
        } catch (NumberFormatException ignored) {
            return DEFAULT_MIN_FOLD_LINES;
        }
    }

    /**
     * @param contentLines 展开态会占用的行数
     * @return true 表示应该折叠
     */
    public static boolean shouldFold(int contentLines) {
        return contentLines > minFoldLines();
    }
}

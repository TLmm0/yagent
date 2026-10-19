import java.util.ArrayList;
import java.util.List;

/** 终端文本折行。 */
public final class Wrap {

    private Wrap() {
    }

    /**
     * 返回文本在终端上实际占用的显示宽度。
     * ANSI 转义序列（形如 ESC [ ... m）不占显示宽度，不应计入。
     */
    public static int displayWidth(String text) {
        if (text == null) {
            return 0;
        }
        return ANSI_SGR.matcher(text).replaceAll("").length();
    }

    /** 形如 ESC [ 31 m、ESC [ 1;33 m 的颜色与样式序列。用 (char) 27 写 ESC，不用 unicode 转义。 */
    private static final java.util.regex.Pattern ANSI_SGR =
            java.util.regex.Pattern.compile((char) 27 + "\\[[0-9;]*m");

    /** 按显示宽度折行。宽度判定一律走 {@link #displayWidth}。 */
    public static List<String> wrap(String text, int width) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty() || width <= 0) {
            return lines;
        }
        StringBuilder current = new StringBuilder();
        for (String word : text.split(" ")) {
            if (current.length() == 0) {
                current.append(word);
            } else if (displayWidth(current + " " + word) <= width) {
                current.append(' ').append(word);
            } else {
                lines.add(current.toString());
                current = new StringBuilder(word);
            }
        }
        if (current.length() > 0) {
            lines.add(current.toString());
        }
        return lines;
    }
}

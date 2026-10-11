import java.util.List;

public final class WrapCheck {

    /** 用 (char) 27 而不是 unicode 转义写 ESC：Java 的 \\uXXXX 在词法分析前就被展开，
     *  写成转义容易在各种工具链里被再处理一遍，直接给码点最省事。 */
    private static final String ESC = String.valueOf((char) 27);

    public static void main(String[] args) {
        int failures = 0;

        String[][] widthCases = {
                {"", "0"},
                {"abc", "3"},
                {ESC + "[31mabc" + ESC + "[0m", "3"},
                {ESC + "[1;33mhello world" + ESC + "[0m", "11"},
                {ESC + "[0m", "0"},
                {"a" + ESC + "[32mb" + ESC + "[0mc", "3"},
                {ESC + "[38;5;204mxyz" + ESC + "[39m", "3"},
                {"plain " + ESC + "[4munderline" + ESC + "[24m", "15"},
        };
        for (String[] pair : widthCases) {
            int expected = Integer.parseInt(pair[1]);
            int actual = Wrap.displayWidth(pair[0]);
            if (actual != expected) {
                System.out.printf("FAIL displayWidth(%s) = %d, expected %d%n",
                        pair[0].replace(ESC, "<ESC>"), actual, expected);
                failures++;
            }
        }

        // 折行必须按显示宽度来：每行的可见宽度不得超过上限。
        String colored = ESC + "[31mred" + ESC + "[0m " + ESC + "[32mgreen" + ESC + "[0m blue";
        List<String> lines = Wrap.wrap(colored, 10);
        for (String line : lines) {
            if (Wrap.displayWidth(line) > 10) {
                System.out.printf("FAIL wrapped line exceeds width 10: visible=%d%n",
                        Wrap.displayWidth(line));
                failures++;
            }
        }
        if (lines.isEmpty()) {
            System.out.println("FAIL wrap returned no lines");
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }
}

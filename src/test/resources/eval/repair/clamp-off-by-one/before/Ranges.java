/** 数值区间工具。 */
public final class Ranges {

    private Ranges() {
    }

    /**
     * 把 value 夹到闭区间 [lo, hi] 内。
     * value 小于 lo 返回 lo，大于 hi 返回 hi，否则原样返回。
     */
    public static int clamp(int value, int lo, int hi) {
        if (value < lo) {
            return lo;
        }
        if (value > hi) {
            return hi - 1;
        }
        return value;
    }
}

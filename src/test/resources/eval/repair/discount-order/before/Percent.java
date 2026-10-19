/** 百分比折扣的取整规则：按「分」四舍五入。 */
public final class Percent {

    private Percent() {
    }

    /** 打 (100 - off)% 的价，例如 off=15 表示减 15%。 */
    public static long applyOff(long cents, int off) {
        return (cents * (100 - off) + 50) / 100;
    }
}

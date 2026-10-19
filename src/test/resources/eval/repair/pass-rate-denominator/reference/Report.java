import java.util.Locale;

/** 把计数器格式化成人看的结论。 */
public final class Report {

    private Report() {
    }

    /**
     * 通过率 = 通过数 / 参与判定的条目数。跳过的条目不进分母——
     * 否则「因为缺 Key 跳过了一半」会被显示成「通过率腰斩」，读出来的结论是错的。
     *
     * <p>格式：保留一位小数加百分号，例如 {@code "75.0%"}。
     * 参与判定的条目数为 0 时返回 {@code "n/a"}。</p>
     */
    public static String passRate(Tally tally) {
        if (tally.counted() == 0) {
            return "n/a";
        }
        double rate = (double) tally.passed() / tally.counted();
        return String.format(Locale.ROOT, "%.1f%%", rate * 100);
    }
}

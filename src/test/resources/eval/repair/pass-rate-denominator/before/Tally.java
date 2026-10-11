/** 一场评测的计数器。 */
public final class Tally {

    private int passed;
    private int failed;
    private int skipped;

    public void recordPass() {
        passed++;
    }

    public void recordFail() {
        failed++;
    }

    /** 前置条件不满足而跳过的条目：既不算通过也不算失败。 */
    public void recordSkip() {
        skipped++;
    }

    public int passed() {
        return passed;
    }

    public int failed() {
        return failed;
    }

    public int skipped() {
        return skipped;
    }

    /** 真正参与判定的条目数：通过 + 失败，<b>不含</b>跳过。 */
    public int counted() {
        return passed + failed;
    }

    /** 记录过的全部条目数，含跳过。用于展示总量，不用于算比率。 */
    public int total() {
        return passed + failed + skipped;
    }
}

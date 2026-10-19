/** 闭区间 [start, end]，单位分钟。端点相接（[1,3] 和 [3,5]）也算重叠。 */
public record Interval(int start, int end) {

    public Interval {
        if (end < start) {
            throw new IllegalArgumentException("end < start: " + start + "," + end);
        }
    }

    public int length() {
        return end - start;
    }
}

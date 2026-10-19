import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 把一组可能互相重叠的区间合并成互不重叠的区间，结果按开始时间升序。 */
public final class IntervalMerger {

    private IntervalMerger() {
    }

    public static List<Interval> merge(List<Interval> input) {
        List<Interval> sorted = new ArrayList<>(input);
        sorted.sort(Comparator.comparingInt(Interval::start));
        List<Interval> merged = new ArrayList<>();
        for (Interval next : sorted) {
            if (merged.isEmpty()) {
                merged.add(next);
                continue;
            }
            Interval last = merged.get(merged.size() - 1);
            if (next.start() <= last.end()) {
                merged.set(merged.size() - 1, new Interval(last.start(), Math.max(last.end(), next.end())));
            } else {
                merged.add(next);
            }
        }
        return merged;
    }
}

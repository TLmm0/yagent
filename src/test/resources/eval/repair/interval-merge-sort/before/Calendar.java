import java.util.ArrayList;
import java.util.List;

/** 一个人的日程：会议可能互相重叠，「忙碌时长」按合并后的区间算，重叠部分只算一次。 */
public final class Calendar {

    private final List<Interval> meetings = new ArrayList<>();

    public Calendar add(int start, int end) {
        meetings.add(new Interval(start, end));
        return this;
    }

    public List<Interval> busyBlocks() {
        return IntervalMerger.merge(meetings);
    }

    public int busyMinutes() {
        int total = 0;
        for (Interval block : busyBlocks()) {
            total += block.length();
        }
        return total;
    }
}

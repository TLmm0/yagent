import java.time.LocalDate;

/** 日期区间，<b>闭区间</b> [start, end]：开始和结束那两天都算在内。 */
public final class DateRange {

    private final LocalDate start;
    private final LocalDate end;

    public DateRange(LocalDate start, LocalDate end) {
        if (end.isBefore(start)) {
            throw new IllegalArgumentException("end before start: " + start + " ~ " + end);
        }
        this.start = start;
        this.end = end;
    }

    public LocalDate start() {
        return start;
    }

    public LocalDate end() {
        return end;
    }

    public boolean contains(LocalDate day) {
        return !day.isBefore(start) && !day.isAfter(end);
    }

    /** 区间包含的天数。 */
    public long days() {
        return end.toEpochDay() - start.toEpochDay() + 1;
    }
}

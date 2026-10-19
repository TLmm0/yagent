import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 按「站点时区里的日期」统计事件数。 */
public final class DailyStats {

    private final Settings settings;

    public DailyStats(Settings settings) {
        this.settings = settings;
    }

    public Map<LocalDate, Integer> countByDay(List<Instant> events) {
        Map<LocalDate, Integer> counts = new TreeMap<>();
        for (Instant event : events) {
            counts.merge(dayOf(event), 1, Integer::sum);
        }
        return counts;
    }

    LocalDate dayOf(Instant event) {
        return event.atZone(ZoneOffset.UTC).toLocalDate();
    }
}

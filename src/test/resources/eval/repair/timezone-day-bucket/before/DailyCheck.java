import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class DailyCheck {

    public static void main(String[] args) {
        int failures = 0;
        DailyStats stats = new DailyStats(Settings.shanghai());

        List<Instant> events = List.of(
                Instant.parse("2026-10-13T23:30:00Z"),   // 北京时间 10-14 07:30
                Instant.parse("2026-10-14T01:00:00Z"),   // 10-14 09:00
                Instant.parse("2026-10-14T15:59:59Z"),   // 10-14 23:59:59
                Instant.parse("2026-10-14T16:00:00Z"));  // 10-15 00:00
        Map<LocalDate, Integer> counts = stats.countByDay(events);
        if (!Integer.valueOf(3).equals(counts.get(LocalDate.of(2026, 10, 14)))
                || !Integer.valueOf(1).equals(counts.get(LocalDate.of(2026, 10, 15)))
                || counts.containsKey(LocalDate.of(2026, 10, 13))) {
            System.out.println("FAIL countByDay = " + counts + ", expected {2026-10-14=3, 2026-10-15=1}");
            failures++;
        }

        String[] zones = {"Asia/Shanghai", "America/New_York", "Europe/London", "Asia/Kolkata", "UTC"};
        for (String zoneName : zones) {
            ZoneId zone = ZoneId.of(zoneName);
            DailyStats s = new DailyStats(new Settings(zone));
            List<Instant> sample = new ArrayList<>();
            ZonedDateTime start = ZonedDateTime.of(2026, 3, 1, 0, 0, 0, 0, zone);
            for (int hour = 0; hour < 24 * 40; hour += 5) {
                sample.add(start.plusHours(hour).plusMinutes(17).toInstant());
            }
            for (Instant instant : sample) {
                LocalDate expected = instant.atZone(zone).toLocalDate();
                if (!s.dayOf(instant).equals(expected)) {
                    if (failures < 5) {
                        System.out.printf("FAIL dayOf(%s) in %s = %s, expected %s%n", instant, zoneName, s.dayOf(instant), expected);
                    }
                    failures++;
                }
            }
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }
}

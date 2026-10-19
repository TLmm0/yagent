import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

public final class ReportCheck {

    public static void main(String[] args) {
        int failures = 0;
        LocalDate base = LocalDate.of(2026, 9, 25);
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            orders.add(new Order("o" + i, base.plusDays(i), 100L * (i + 1)));
        }

        for (int from = 0; from < 20; from++) {
            for (int to = from; to < 20; to++) {
                DateRange range = new DateRange(base.plusDays(from), base.plusDays(to));
                long expectedSum = 0;
                for (int i = from; i <= to; i++) {
                    expectedSum += 100L * (i + 1);
                }
                long expectedCount = to - from + 1;
                long sum = SalesReport.totalCents(orders, range);
                long count = SalesReport.count(orders, range);
                if (sum != expectedSum || count != expectedCount) {
                    if (failures < 5) {
                        System.out.printf("FAIL range %s ~ %s: total=%d count=%d, expected total=%d count=%d%n",
                                range.start(), range.end(), sum, count, expectedSum, expectedCount);
                    }
                    failures++;
                }
                if (range.days() != expectedCount) {
                    System.out.printf("FAIL days() of %s ~ %s = %d, expected %d%n",
                            range.start(), range.end(), range.days(), expectedCount);
                    failures++;
                }
            }
        }

        DateRange october = new DateRange(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31));
        if (october.contains(LocalDate.of(2026, 9, 30)) || october.contains(LocalDate.of(2026, 11, 1))) {
            System.out.println("FAIL range must not include days outside [start, end]");
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }
}

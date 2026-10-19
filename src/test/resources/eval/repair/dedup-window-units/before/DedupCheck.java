import java.time.Duration;

public final class DedupCheck {

    private static final class ManualClock implements Clock {
        long now = 1_700_000_000_000L;

        @Override
        public long millis() {
            return now;
        }
    }

    public static void main(String[] args) {
        int failures = 0;

        ManualClock clock = new ManualClock();
        MessageHandler handler = new MessageHandler(new Deduplicator(Duration.ofMinutes(10), clock));
        handler.onMessage("m1", "a");
        clock.now += 3_000;
        handler.onMessage("m1", "a-retry");
        clock.now += 9 * 60_000;
        handler.onMessage("m1", "a-retry-2");
        if (handler.processed().size() != 1) {
            System.out.println("FAIL redelivery within the 10-minute window was processed again: " + handler.processed());
            failures++;
        }
        clock.now += 2 * 60_000;
        handler.onMessage("m1", "a-much-later");
        if (handler.processed().size() != 2) {
            System.out.println("FAIL after the window the message should count as new: " + handler.processed());
            failures++;
        }

        long[] windowsSeconds = {1, 5, 30, 600, 3600};
        for (long seconds : windowsSeconds) {
            ManualClock c = new ManualClock();
            Deduplicator dedup = new Deduplicator(Duration.ofSeconds(seconds), c);
            long windowMillis = seconds * 1000;
            dedup.firstTime("x");
            long[] offsets = {1, windowMillis / 2, windowMillis - 1, windowMillis};
            for (long offset : offsets) {
                ManualClock probeClock = new ManualClock();
                Deduplicator probe = new Deduplicator(Duration.ofSeconds(seconds), probeClock);
                probe.firstTime("x");
                probeClock.now += offset;
                if (probe.firstTime("x")) {
                    if (failures < 5) {
                        System.out.printf("FAIL window=%ds: duplicate %dms later was treated as new%n", seconds, offset);
                    }
                    failures++;
                }
            }
            ManualClock lateClock = new ManualClock();
            Deduplicator late = new Deduplicator(Duration.ofSeconds(seconds), lateClock);
            late.firstTime("x");
            lateClock.now += windowMillis + 1;
            if (!late.firstTime("x")) {
                System.out.printf("FAIL window=%ds: message %dms later should be new again%n", seconds, windowMillis + 1);
                failures++;
            }
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }
}

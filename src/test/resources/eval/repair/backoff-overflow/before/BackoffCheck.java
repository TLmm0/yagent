import java.math.BigInteger;
import java.util.List;

public final class BackoffCheck {

    public static void main(String[] args) {
        int failures = 0;
        long[][] configs = {
                {1, 1}, {1, 1_000}, {100, 30_000}, {250, 60_000}, {1_000, 300_000},
                {7, Long.MAX_VALUE}, {1, Long.MAX_VALUE}, {3_000, 3_000}, {Long.MAX_VALUE / 2, Long.MAX_VALUE}
        };
        for (long[] config : configs) {
            Backoff backoff = new Backoff(config[0], config[1]);
            long previous = 0;
            for (int attempt = 0; attempt <= 200; attempt++) {
                long expected = expected(config[0], config[1], attempt);
                long actual = backoff.delayMillis(attempt);
                if (actual != expected) {
                    if (failures < 5) {
                        System.out.printf("FAIL delay(base=%d, max=%d, attempt=%d) = %d, expected %d%n",
                                config[0], config[1], attempt, actual, expected);
                    }
                    failures++;
                }
                if (actual < previous) {
                    if (failures < 5) {
                        System.out.printf("FAIL delay went down at attempt %d (base=%d, max=%d): %d -> %d%n",
                                attempt, config[0], config[1], previous, actual);
                    }
                    failures++;
                }
                previous = actual;
            }
        }

        List<Long> schedule = new RetryPolicy(80, new Backoff(500, 120_000)).schedule();
        for (long delay : schedule) {
            if (delay <= 0 || delay > 120_000) {
                System.out.println("FAIL schedule contains " + delay);
                failures++;
                break;
            }
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static long expected(long base, long max, int attempt) {
        BigInteger exact = BigInteger.valueOf(base).shiftLeft(attempt);
        return exact.min(BigInteger.valueOf(max)).longValueExact();
    }
}

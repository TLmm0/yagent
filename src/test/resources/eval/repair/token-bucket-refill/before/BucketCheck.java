public final class BucketCheck {

    private static final class ManualClock implements Clock {
        long now = 1_000_000L;

        @Override
        public long millis() {
            return now;
        }
    }

    public static void main(String[] args) {
        int failures = 0;

        // 每秒 1 个、容量 2；调用方每 300ms 来一次，持续 30 秒 → 约 2 + 30 = 32 次放行
        failures += scenario(2, 1.0, 300, 100, 31, 33);
        // 每秒 10 个、容量 5；每 50ms 一次，持续 4 秒 → 约 5 + 40 = 45 次
        failures += scenario(5, 10.0, 50, 80, 44, 46);
        // 每秒 0.5 个、容量 1；每 700ms 一次，持续 14 秒 → 约 1 + 7 = 8 次
        failures += scenario(1, 0.5, 700, 20, 7, 9);
        // 间隔大于 1 秒时也必须正确：每 1500ms 一次、每秒 1 个、容量 1 → 每次都放行
        failures += scenario(1, 1.0, 1500, 20, 20, 20);

        // 补充不能超过容量：闲置很久以后，最多一口气放行 capacity 次
        ManualClock clock = new ManualClock();
        TokenBucket bucket = new TokenBucket(3, 2.0, clock);
        clock.now += 3_600_000;
        int burst = 0;
        while (bucket.tryAcquire()) {
            burst++;
            if (burst > 100) {
                break;
            }
        }
        if (burst != 3) {
            System.out.println("FAIL after a long idle period the burst was " + burst + ", expected capacity 3");
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int scenario(int capacity, double rate, long intervalMillis, int calls, int min, int max) {
        ManualClock clock = new ManualClock();
        RateLimiter limiter = new RateLimiter(capacity, rate, clock);
        int allowed = 0;
        for (int i = 0; i < calls; i++) {
            if (limiter.allow("client")) {
                allowed++;
            }
            clock.now += intervalMillis;
        }
        if (allowed < min || allowed > max) {
            System.out.printf("FAIL capacity=%d rate=%.1f/s, a call every %dms x %d: allowed %d, expected %d..%d%n",
                    capacity, rate, intervalMillis, calls, allowed, min, max);
            return 1;
        }
        return 0;
    }
}

import java.util.ArrayList;
import java.util.List;

/** 重试策略：最多重试 maxAttempts 次，每次之间按 Backoff 等待。 */
public final class RetryPolicy {

    private final int maxAttempts;
    private final Backoff backoff;

    public RetryPolicy(int maxAttempts, Backoff backoff) {
        this.maxAttempts = maxAttempts;
        this.backoff = backoff;
    }

    /** 每次重试之前要等多久，按顺序排列。 */
    public List<Long> schedule() {
        List<Long> delays = new ArrayList<>();
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            delays.add(backoff.delayMillis(attempt));
        }
        return delays;
    }

    public long totalWaitMillis() {
        long total = 0;
        for (long delay : schedule()) {
            total += delay;
        }
        return total;
    }
}

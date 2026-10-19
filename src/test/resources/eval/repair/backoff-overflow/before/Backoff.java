/**
 * 指数退避：第 attempt 次重试（从 0 开始）等待 base × 2^attempt 毫秒，
 * 但最多不超过 max 毫秒。attempt 再大，等待时间也只会停在 max，不会变小、更不会变成负数。
 */
public final class Backoff {

    private final long baseMillis;
    private final long maxMillis;

    public Backoff(long baseMillis, long maxMillis) {
        if (baseMillis <= 0 || maxMillis < baseMillis) {
            throw new IllegalArgumentException("need 0 < base <= max");
        }
        this.baseMillis = baseMillis;
        this.maxMillis = maxMillis;
    }

    public long delayMillis(int attempt) {
        if (attempt < 0) {
            throw new IllegalArgumentException("attempt must be >= 0");
        }
        long delay = baseMillis << attempt;
        return Math.min(delay, maxMillis);
    }
}

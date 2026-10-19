/**
 * 令牌桶限流。桶容量 capacity，一开始是满的；令牌按 tokensPerSecond 的速率<b>连续</b>补充
 * （不足一秒也按比例补，可以补出小数个令牌），最多补满 capacity。
 * 每次 tryAcquire 消耗一个令牌，令牌不足 1 个时拒绝。
 */
public final class TokenBucket {

    private final double capacity;
    private final double tokensPerSecond;
    private final Clock clock;
    private double tokens;
    private long lastRefillMillis;

    public TokenBucket(int capacity, double tokensPerSecond, Clock clock) {
        this.capacity = capacity;
        this.tokensPerSecond = tokensPerSecond;
        this.clock = clock;
        this.tokens = capacity;
        this.lastRefillMillis = clock.millis();
    }

    public synchronized boolean tryAcquire() {
        refill();
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }

    private void refill() {
        long now = clock.millis();
        long elapsedMillis = now - lastRefillMillis;
        tokens = Math.min(capacity, tokens + (elapsedMillis / 1000) * tokensPerSecond);
        lastRefillMillis = now;
    }
}

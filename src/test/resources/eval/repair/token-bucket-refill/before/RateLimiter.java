import java.util.HashMap;
import java.util.Map;

/** 每个调用方一个令牌桶。 */
public final class RateLimiter {

    private final int capacity;
    private final double tokensPerSecond;
    private final Clock clock;
    private final Map<String, TokenBucket> buckets = new HashMap<>();

    public RateLimiter(int capacity, double tokensPerSecond, Clock clock) {
        this.capacity = capacity;
        this.tokensPerSecond = tokensPerSecond;
        this.clock = clock;
    }

    public synchronized boolean allow(String caller) {
        return buckets.computeIfAbsent(caller, c -> new TokenBucket(capacity, tokensPerSecond, clock)).tryAcquire();
    }
}

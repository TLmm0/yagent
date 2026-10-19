import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 消息去重：同一个 messageId 在去重窗口内第二次出现就判为重复。
 * 距离上次<b>首次见到</b>已经超过窗口的，当成新消息重新计时。
 */
public final class Deduplicator {

    private final Duration window;
    private final Clock clock;
    private final Map<String, Long> firstSeenAt = new HashMap<>();

    public Deduplicator(Duration window, Clock clock) {
        this.window = window;
        this.clock = clock;
    }

    /** @return true 表示第一次见到（应当处理），false 表示窗口内的重复（应当丢弃）。 */
    public synchronized boolean firstTime(String messageId) {
        long now = clock.millis();
        evictExpired(now);
        if (firstSeenAt.containsKey(messageId)) {
            return false;
        }
        firstSeenAt.put(messageId, now);
        return true;
    }

    private void evictExpired(long now) {
        Iterator<Map.Entry<String, Long>> it = firstSeenAt.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > window.getSeconds()) {
                it.remove();
            }
        }
    }

    public synchronized int tracked() {
        return firstSeenAt.size();
    }
}

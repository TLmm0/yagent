import java.util.ArrayList;
import java.util.List;

/** 收到消息后先去重，再交给业务处理。 */
public final class MessageHandler {

    private final Deduplicator deduplicator;
    private final List<String> processed = new ArrayList<>();

    public MessageHandler(Deduplicator deduplicator) {
        this.deduplicator = deduplicator;
    }

    public void onMessage(String messageId, String payload) {
        if (deduplicator.firstTime(messageId)) {
            processed.add(messageId + ":" + payload);
        }
    }

    public List<String> processed() {
        return List.copyOf(processed);
    }
}

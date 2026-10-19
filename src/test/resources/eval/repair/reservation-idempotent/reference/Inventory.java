import java.util.HashMap;
import java.util.Map;

/** 库存：下单时预占，取消时归还。 */
public final class Inventory {

    private final Map<String, Integer> available = new HashMap<>();
    private final Map<String, Reservation> reservations = new HashMap<>();

    public void stock(String sku, int quantity) {
        available.merge(sku, quantity, Integer::sum);
    }

    public int available(String sku) {
        return available.getOrDefault(sku, 0);
    }

    /** 预占库存；不够时返回 false，什么都不改。同一订单只能预占一次。 */
    public boolean reserve(String orderId, String sku, int quantity) {
        if (reservations.containsKey(orderId)) {
            throw new IllegalStateException("order already reserved: " + orderId);
        }
        if (quantity <= 0 || available(sku) < quantity) {
            return false;
        }
        available.put(sku, available(sku) - quantity);
        reservations.put(orderId, new Reservation(orderId, sku, quantity));
        return true;
    }

    /**
     * 归还订单预占的库存。<b>幂等</b>：同一订单重复调用（比如取消消息被重投）只归还一次；
     * 没预占过的订单什么都不做。
     */
    public void release(String orderId) {
        // remove 而不是 get：归还之后这笔预占就不存在了，重复取消拿到 null 直接返回
        Reservation reservation = reservations.remove(orderId);
        if (reservation == null) {
            return;
        }
        available.merge(reservation.sku(), reservation.quantity(), Integer::sum);
    }

    public int activeReservations() {
        return reservations.size();
    }
}

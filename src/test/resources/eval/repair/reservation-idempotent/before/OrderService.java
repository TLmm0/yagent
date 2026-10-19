/** 订单服务：取消订单会触发库存归还；消息队列是「至少一次」投递，取消可能被处理多次。 */
public final class OrderService {

    private final Inventory inventory;

    public OrderService(Inventory inventory) {
        this.inventory = inventory;
    }

    public boolean place(String orderId, String sku, int quantity) {
        return inventory.reserve(orderId, sku, quantity);
    }

    public void onCancelMessage(String orderId) {
        inventory.release(orderId);
    }
}

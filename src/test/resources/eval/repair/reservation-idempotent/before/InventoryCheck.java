import java.util.Random;

public final class InventoryCheck {

    public static void main(String[] args) {
        int failures = 0;

        Inventory inventory = new Inventory();
        inventory.stock("sku-1", 10);
        OrderService orders = new OrderService(inventory);
        orders.place("o-1", "sku-1", 3);
        orders.onCancelMessage("o-1");
        orders.onCancelMessage("o-1");
        orders.onCancelMessage("o-1");
        if (inventory.available("sku-1") != 10) {
            System.out.println("FAIL cancelling the same order 3 times left available = "
                    + inventory.available("sku-1") + ", expected 10");
            failures++;
        }
        if (inventory.activeReservations() != 0) {
            System.out.println("FAIL a cancelled order should not stay reserved");
            failures++;
        }
        orders.onCancelMessage("never-placed");
        if (inventory.available("sku-1") != 10) {
            System.out.println("FAIL releasing an unknown order changed stock");
            failures++;
        }

        // 随机的下单 / 重复取消序列：库存守恒
        Random random = new Random(5L);
        for (int round = 0; round < 200; round++) {
            Inventory inv = new Inventory();
            inv.stock("a", 50);
            int reservedNow = 0;
            java.util.Map<String, Integer> live = new java.util.HashMap<>();
            for (int step = 0; step < 40; step++) {
                String orderId = "o" + random.nextInt(12);
                if (random.nextBoolean() && !live.containsKey(orderId)) {
                    int qty = 1 + random.nextInt(6);
                    try {
                        if (inv.reserve(orderId, "a", qty)) {
                            live.put(orderId, qty);
                            reservedNow += qty;
                        }
                    } catch (IllegalStateException alreadyReserved) {
                        // 订单号复用了，参照模型里同样当作已存在
                    }
                } else {
                    Integer qty = live.remove(orderId);
                    if (qty != null) {
                        reservedNow -= qty;
                    }
                    inv.release(orderId);
                    if (random.nextBoolean()) {
                        inv.release(orderId);
                    }
                }
                if (inv.available("a") != 50 - reservedNow) {
                    if (failures < 5) {
                        System.out.printf("FAIL round %d step %d: available=%d, expected %d%n",
                                round, step, inv.available("a"), 50 - reservedNow);
                    }
                    failures++;
                    break;
                }
            }
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }
}

import java.util.List;

/** 按日期区间汇总订单金额。 */
public final class SalesReport {

    private SalesReport() {
    }

    public static long totalCents(List<Order> orders, DateRange range) {
        long sum = 0;
        for (Order order : orders) {
            if (range.contains(order.placedOn())) {
                sum += order.amountCents();
            }
        }
        return sum;
    }

    public static long count(List<Order> orders, DateRange range) {
        return orders.stream().filter(o -> range.contains(o.placedOn())).count();
    }
}

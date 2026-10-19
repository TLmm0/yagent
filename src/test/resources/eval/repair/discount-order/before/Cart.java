import java.util.ArrayList;
import java.util.List;

/** 购物车：小计是各商品单价 × 数量之和。 */
public final class Cart {

    private final List<long[]> lines = new ArrayList<>();

    public Cart add(long unitCents, int quantity) {
        lines.add(new long[]{unitCents, quantity});
        return this;
    }

    public long subtotalCents() {
        long sum = 0;
        for (long[] line : lines) {
            sum += line[0] * line[1];
        }
        return sum;
    }

    public long checkout(int memberOffPercent, Coupon coupon) {
        return PriceCalculator.finalPrice(subtotalCents(), memberOffPercent, coupon);
    }
}

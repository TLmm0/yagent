import java.util.ArrayList;
import java.util.List;

/** 一张发票：总额就是各行金额之和，不再二次舍入。 */
public final class Invoice {

    private final List<LineItem> items = new ArrayList<>();

    public Invoice add(LineItem item) {
        items.add(item);
        return this;
    }

    public List<LineItem> items() {
        return List.copyOf(items);
    }

    public Money total() {
        Money sum = Money.ZERO;
        for (LineItem item : items) {
            sum = sum.plus(item.subtotal());
        }
        return sum;
    }
}

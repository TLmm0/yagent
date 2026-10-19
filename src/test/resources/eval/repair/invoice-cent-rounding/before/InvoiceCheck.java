import java.math.BigDecimal;
import java.math.RoundingMode;

public final class InvoiceCheck {

    public static void main(String[] args) {
        int failures = 0;
        long[] prices = {1, 3, 7, 99, 333, 1999, 2550, 4999, 12345};
        int[] quantities = {0, 1, 2, 3, 7, 13};
        int[] discounts = {0, 1, 5, 7, 10, 15, 33, 50, 99, 100};
        for (long price : prices) {
            for (int qty : quantities) {
                for (int pct : discounts) {
                    long expected = expectedCents(price, qty, pct);
                    long actual = new LineItem("x", price, qty, pct).subtotal().cents();
                    if (actual != expected) {
                        if (failures < 5) {
                            System.out.printf("FAIL line(price=%d, qty=%d, discount=%d%%) = %d cents, expected %d%n",
                                    price, qty, pct, actual, expected);
                        }
                        failures++;
                    }
                }
            }
        }

        Invoice invoice = new Invoice()
                .add(new LineItem("coffee", 333, 1, 10))
                .add(new LineItem("cake", 1999, 3, 15))
                .add(new LineItem("tea", 7, 1, 50));
        long expectedTotal = expectedCents(333, 1, 10) + expectedCents(1999, 3, 15) + expectedCents(7, 1, 50);
        if (invoice.total().cents() != expectedTotal) {
            System.out.printf("FAIL invoice total = %s, expected %s%n", invoice.total(), Money.ofCents(expectedTotal));
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static long expectedCents(long price, int qty, int pct) {
        return BigDecimal.valueOf(price)
                .multiply(BigDecimal.valueOf(qty))
                .multiply(BigDecimal.valueOf(100 - pct))
                .divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP)
                .longValueExact();
    }
}

public final class PriceCheck {

    public static void main(String[] args) {
        int failures = 0;

        // 小计 300 元，会员 9 折 → 270 元，不够「满 300 减 50」→ 应付 270 元
        long price = new Cart().add(15_000, 2).checkout(10, new Coupon(30_000, 5_000));
        if (price != 27_000) {
            System.out.printf("FAIL 300 元 9 折 + 满 300 减 50 = %d 分，expected 27000（打折后不满 300，券不能用）%n", price);
            failures++;
        }

        long[] subtotals = {0, 999, 10_000, 19_999, 20_000, 29_900, 30_000, 45_678, 100_000};
        int[] offs = {0, 5, 10, 12, 20, 50, 100};
        Coupon[] coupons = {null, new Coupon(20_000, 3_000), new Coupon(30_000, 5_000), new Coupon(0, 1_000), new Coupon(10_000, 200_000)};
        for (long subtotal : subtotals) {
            for (int off : offs) {
                for (Coupon coupon : coupons) {
                    long expected = Percent.applyOff(subtotal, off);
                    if (coupon != null && expected >= coupon.thresholdCents()) {
                        expected -= coupon.amountCents();
                    }
                    expected = Math.max(0, expected);
                    long actual = PriceCalculator.finalPrice(subtotal, off, coupon);
                    if (actual != expected) {
                        if (failures < 6) {
                            System.out.printf("FAIL finalPrice(subtotal=%d, off=%d%%, coupon=%s) = %d, expected %d%n",
                                    subtotal, off, coupon, actual, expected);
                        }
                        failures++;
                    }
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

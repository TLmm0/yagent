/** 发票上的一行明细。 */
public final class LineItem {

    private final String name;
    private final long unitPriceCents;
    private final int quantity;
    private final int discountPercent;

    /**
     * @param unitPriceCents  单价，单位分
     * @param quantity        数量
     * @param discountPercent 折扣百分比，0~100；15 表示减 15%
     */
    public LineItem(String name, long unitPriceCents, int quantity, int discountPercent) {
        if (quantity < 0 || discountPercent < 0 || discountPercent > 100) {
            throw new IllegalArgumentException("bad line item: " + name);
        }
        this.name = name;
        this.unitPriceCents = unitPriceCents;
        this.quantity = quantity;
        this.discountPercent = discountPercent;
    }

    public String name() {
        return name;
    }

    /**
     * 这一行的金额 = 单价 × 数量 × (100 - 折扣百分比) / 100，
     * 结果按「分」四舍五入（半分进位，与财务系统一致）。
     */
    public Money subtotal() {
        long gross = unitPriceCents * quantity;
        // 先乘后除，加 50 再整除即「半分进位」；直接整除会把零头一律舍掉
        return Money.ofCents((gross * (100 - discountPercent) + 50) / 100);
    }
}

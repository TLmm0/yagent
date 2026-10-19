/**
 * 结算价的计算顺序（与活动规则文档一致，不能调换）：
 * <ol>
 *   <li>先按会员折扣打折（{@link Percent#applyOff}）</li>
 *   <li>再看打折<b>之后</b>的金额够不够满减门槛，够就减掉满减额</li>
 *   <li>结果最低是 0，不会倒找钱</li>
 * </ol>
 * 没有会员折扣时 memberOffPercent 传 0；没有券时 coupon 传 null。
 */
public final class PriceCalculator {

    private PriceCalculator() {
    }

    public static long finalPrice(long subtotalCents, int memberOffPercent, Coupon coupon) {
        long price = subtotalCents;
        if (coupon != null && price >= coupon.thresholdCents()) {
            price -= coupon.amountCents();
        }
        price = Percent.applyOff(price, memberOffPercent);
        return Math.max(0, price);
    }
}

/** 满减券：金额达到 thresholdCents 才能用，用了减 amountCents。 */
public record Coupon(long thresholdCents, long amountCents) {
}

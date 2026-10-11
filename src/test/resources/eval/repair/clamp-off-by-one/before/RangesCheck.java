public final class RangesCheck {
    public static void main(String[] args) {
        int failures = 0;
        for (int lo = -3; lo <= 3; lo++) {
            for (int hi = lo; hi <= lo + 6; hi++) {
                for (int v = lo - 4; v <= hi + 4; v++) {
                    int expected = v < lo ? lo : (v > hi ? hi : v);
                    int actual = Ranges.clamp(v, lo, hi);
                    if (actual != expected) {
                        if (failures < 5) {
                            System.out.printf("FAIL clamp(%d, %d, %d) = %d, expected %d%n",
                                    v, lo, hi, actual, expected);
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

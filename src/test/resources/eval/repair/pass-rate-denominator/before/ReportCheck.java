public final class ReportCheck {

    public static void main(String[] args) {
        int failures = 0;
        failures += expect(0, 0, 0, "n/a");
        failures += expect(0, 0, 5, "n/a");
        failures += expect(3, 1, 0, "75.0%");
        failures += expect(3, 1, 4, "75.0%");
        failures += expect(1, 1, 8, "50.0%");
        failures += expect(2, 1, 3, "66.7%");
        failures += expect(4, 0, 0, "100.0%");
        failures += expect(4, 0, 10, "100.0%");
        failures += expect(0, 3, 2, "0.0%");
        failures += expect(12, 3, 1, "80.0%");

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expect(int passed, int failed, int skipped, String expected) {
        Tally tally = new Tally();
        for (int i = 0; i < passed; i++) {
            tally.recordPass();
        }
        for (int i = 0; i < failed; i++) {
            tally.recordFail();
        }
        for (int i = 0; i < skipped; i++) {
            tally.recordSkip();
        }
        String actual;
        try {
            actual = Report.passRate(tally);
        } catch (RuntimeException e) {
            System.out.printf("FAIL passRate(pass=%d fail=%d skip=%d) threw %s%n",
                    passed, failed, skipped, e);
            return 1;
        }
        if (!expected.equals(actual)) {
            System.out.printf("FAIL passRate(pass=%d fail=%d skip=%d) = %s, expected %s%n",
                    passed, failed, skipped, actual, expected);
            return 1;
        }
        return 0;
    }
}

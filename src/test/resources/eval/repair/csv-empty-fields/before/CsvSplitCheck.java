import java.util.List;

public final class CsvSplitCheck {

    public static void main(String[] args) {
        int failures = 0;
        failures += expect(null, List.of());
        failures += expect("", List.of());
        failures += expect("a", List.of("a"));
        failures += expect("a,b", List.of("a", "b"));
        failures += expect("a,b,c", List.of("a", "b", "c"));
        failures += expect("a,,b", List.of("a", "", "b"));
        failures += expect("a,", List.of("a", ""));
        failures += expect(",a", List.of("", "a"));
        failures += expect(",", List.of("", ""));
        failures += expect(",,", List.of("", "", ""));
        failures += expect("a,,,b", List.of("a", "", "", "b"));

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expect(String input, List<String> expected) {
        List<String> actual;
        try {
            actual = CsvSplit.split(input);
        } catch (RuntimeException e) {
            System.out.printf("FAIL split(%s) threw %s%n", show(input), e);
            return 1;
        }
        if (actual == null || !actual.equals(expected)) {
            System.out.printf("FAIL split(%s) = %s, expected %s%n", show(input), actual, expected);
            return 1;
        }
        return 0;
    }

    private static String show(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }
}

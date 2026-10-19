import java.util.Random;

public final class CalcCheck {

    public static void main(String[] args) {
        int failures = 0;
        String[][] fixed = {
                {"1+2", "3"}, {"2+3*4", "14"}, {"(2+3)*4", "20"}, {"10-4-3", "3"}, {"8/4/2", "1"},
                {"100/10*3", "30"}, {"2*3-4/2", "4"}, {"7-(3-1)", "5"}, {"1-2+3", "2"}, {"20/5-2*3+1", "-1"},
                {" 6 * ( 7 - 2 ) / 3 ", "10"}, {"9-3-2-1", "3"}, {"64/4/2/2", "4"}
        };
        for (String[] pair : fixed) {
            failures += expect(pair[0], Long.parseLong(pair[1]));
        }

        Random random = new Random(42L);
        for (int i = 0; i < 400; i++) {
            StringBuilder expr = new StringBuilder();
            int terms = 2 + random.nextInt(5);
            for (int t = 0; t < terms; t++) {
                if (t > 0) {
                    expr.append("+-*/".charAt(random.nextInt(4)));
                }
                expr.append(1 + random.nextInt(20));
            }
            String text = expr.toString();
            long expected;
            try {
                expected = new Reference(text).parse();
            } catch (ArithmeticException e) {
                continue;
            }
            failures += expect(text, expected);
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expect(String expression, long expected) {
        long actual;
        try {
            actual = Calculator.evaluate(expression);
        } catch (RuntimeException e) {
            System.out.printf("FAIL evaluate(\"%s\") threw %s%n", expression, e);
            return 1;
        }
        if (actual != expected) {
            System.out.printf("FAIL evaluate(\"%s\") = %d, expected %d%n", expression, actual, expected);
            return 1;
        }
        return 0;
    }

    /** 独立实现的递归下降求值，作参照。 */
    private static final class Reference {
        private final String s;
        private int pos;

        Reference(String s) {
            this.s = s.replace(" ", "");
        }

        long parse() {
            long value = term();
            while (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                char op = s.charAt(pos++);
                long right = term();
                value = op == '+' ? value + right : value - right;
            }
            return value;
        }

        private long term() {
            long value = factor();
            while (pos < s.length() && (s.charAt(pos) == '*' || s.charAt(pos) == '/')) {
                char op = s.charAt(pos++);
                long right = factor();
                value = op == '*' ? value * right : value / right;
            }
            return value;
        }

        private long factor() {
            if (s.charAt(pos) == '(') {
                pos++;
                long value = parse();
                pos++;
                return value;
            }
            int start = pos;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                pos++;
            }
            return Long.parseLong(s.substring(start, pos));
        }
    }
}

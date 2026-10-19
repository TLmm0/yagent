import java.util.List;
import java.util.Map;

public final class WordCountCheck {

    public static void main(String[] args) {
        int failures = 0;
        failures += expectTokens("Hello, hello!", List.of("hello", "hello"));
        failures += expectTokens("  spaced   out  ", List.of("spaced", "out"));
        failures += expectTokens("line1\nline2\tline3", List.of("line1", "line2", "line3"));
        failures += expectTokens("a-b_c.d/e", List.of("a", "b", "c", "d", "e"));
        failures += expectTokens("Don't stop", List.of("don", "t", "stop"));
        failures += expectTokens("(x) [y] {z}", List.of("x", "y", "z"));
        failures += expectTokens("...", List.of());
        failures += expectTokens("", List.of());
        failures += expectTokens(null, List.of());
        failures += expectTokens("R2D2 & C3PO", List.of("r2d2", "c3po"));

        String text = "The cat sat. The cat ran! A dog? The DOG, the dog.";
        Map<String, Integer> counts = WordCounter.count(text);
        if (!Integer.valueOf(4).equals(counts.get("the")) || !Integer.valueOf(3).equals(counts.get("dog"))
                || !Integer.valueOf(2).equals(counts.get("cat"))) {
            System.out.println("FAIL count(...) = " + counts + ", expected the=4 dog=3 cat=2");
            failures++;
        }
        List<String> top = WordCounter.top(text, 3);
        if (!top.equals(List.of("the", "dog", "cat"))) {
            System.out.println("FAIL top(3) = " + top + ", expected [the, dog, cat]");
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expectTokens(String input, List<String> expected) {
        List<String> actual = Tokenizer.tokenize(input);
        if (!actual.equals(expected)) {
            System.out.printf("FAIL tokenize(%s) = %s, expected %s%n",
                    input == null ? "null" : "\"" + input.replace("\n", "\\n").replace("\t", "\\t") + "\"", actual, expected);
            return 1;
        }
        return 0;
    }
}

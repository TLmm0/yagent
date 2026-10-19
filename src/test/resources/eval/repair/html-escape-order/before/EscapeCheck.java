import java.util.Map;
import java.util.Random;

public final class EscapeCheck {

    public static void main(String[] args) {
        int failures = 0;
        String[][] cases = {
                {"plain", "plain"},
                {"a < b", "a &lt; b"},
                {"Tom & Jerry", "Tom &amp; Jerry"},
                {"<script>alert('x')</script>", "&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;"},
                {"say \"hi\"", "say &quot;hi&quot;"},
                {"&lt;", "&amp;lt;"},
                {"5 > 3 && 2 < 4", "5 &gt; 3 &amp;&amp; 2 &lt; 4"},
                {"中文 <标签>", "中文 &lt;标签&gt;"},
                {"", ""},
        };
        for (String[] c : cases) {
            String actual = HtmlEscaper.escape(c[0]);
            if (!actual.equals(c[1])) {
                System.out.printf("FAIL escape(%s) = %s, expected %s%n", c[0], actual, c[1]);
                failures++;
            }
        }

        Random random = new Random(3L);
        String alphabet = "ab<>&\"' 中";
        for (int i = 0; i < 500; i++) {
            StringBuilder sb = new StringBuilder();
            int n = random.nextInt(12);
            for (int k = 0; k < n; k++) {
                sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            String input = sb.toString();
            String expected = reference(input);
            String actual = HtmlEscaper.escape(input);
            if (!actual.equals(expected)) {
                if (failures < 8) {
                    System.out.printf("FAIL escape(%s) = %s, expected %s%n", input, actual, expected);
                }
                failures++;
            }
        }

        String page = new Template("<p>Hello, {{name}}!</p>").render(Map.of("name", "<b>Ann & Bob</b>"));
        if (!page.equals("<p>Hello, &lt;b&gt;Ann &amp; Bob&lt;/b&gt;!</p>")) {
            System.out.println("FAIL template rendered " + page);
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static String reference(String text) {
        StringBuilder out = new StringBuilder();
        for (char c : text.toCharArray()) {
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}

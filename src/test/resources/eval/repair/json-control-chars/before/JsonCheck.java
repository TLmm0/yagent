import java.util.List;

public final class JsonCheck {

    public static void main(String[] args) {
        int failures = 0;
        failures += expect("plain", "\"plain\"");
        failures += expect("say \"hi\"", "\"say \\\"hi\\\"\"");
        failures += expect("C:\\temp", "\"C:\\\\temp\"");
        failures += expect("line1\nline2", "\"line1\\nline2\"");
        failures += expect("a\tb\rc", "\"a\\tb\\rc\"");
        failures += expect("\b\f", "\"\\b\\f\"");
        failures += expect("中文，没问题", "\"中文，没问题\"");
        failures += expect("/slash/", "\"/slash/\"");
        failures += expect("\u007f", "\"\u007f\"");

        for (char c = 0; c < 0x20; c++) {
            String expected = switch (c) {
                case '\b' -> "\\b";
                case '\f' -> "\\f";
                case '\n' -> "\\n";
                case '\r' -> "\\r";
                case '\t' -> "\\t";
                default -> String.format("\\u%04x", (int) c);
            };
            failures += expect(String.valueOf(c), "\"" + expected + "\"");
        }

        String json = NoteExporter.export(List.of(
                new NoteExporter.Note(1, "周会", "进展：\n- 上线\n- 回滚演练"),
                new NoteExporter.Note(2, "tab\there", "")));
        String expectedJson = "[{\"id\":1,\"title\":\"周会\",\"body\":\"进展：\\n- 上线\\n- 回滚演练\"},"
                + "{\"id\":2,\"title\":\"tab\\there\",\"body\":\"\"}]";
        if (!json.equals(expectedJson)) {
            System.out.println("FAIL export gave " + json.replace("\n", "<LF>").replace("\t", "<TAB>"));
            failures++;
        }
        for (char c : json.toCharArray()) {
            if (c < 0x20) {
                System.out.println("FAIL exported JSON contains a raw control character U+" + String.format("%04X", (int) c));
                failures++;
                break;
            }
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expect(String input, String expected) {
        String actual = JsonWriter.quote(input);
        if (!actual.equals(expected)) {
            System.out.printf("FAIL quote(%s) = %s, expected %s%n", show(input), show(actual), show(expected));
            return 1;
        }
        return 0;
    }

    private static String show(String s) {
        StringBuilder out = new StringBuilder();
        for (char c : s.toCharArray()) {
            out.append(c < 0x20 ? String.format("<U+%04X>", (int) c) : String.valueOf(c));
        }
        return out.toString();
    }
}

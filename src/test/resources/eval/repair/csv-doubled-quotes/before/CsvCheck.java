import java.util.List;
import java.util.Map;

public final class CsvCheck {

    public static void main(String[] args) {
        int failures = 0;
        failures += expect("a,b,c", List.of("a", "b", "c"));
        failures += expect("a,,c", List.of("a", "", "c"));
        failures += expect("\"x,y\",z", List.of("x,y", "z"));
        failures += expect("\"he said \"\"hi\"\"\",ok", List.of("he said \"hi\"", "ok"));
        failures += expect("\"\"\"\"", List.of("\""));
        failures += expect("\"\"", List.of(""));
        failures += expect("\"a\"\"\",\"\"\"b\"", List.of("a\"", "\"b"));
        failures += expect("1,\"多行备注里有, 逗号和 \"\"引号\"\"\",3", List.of("1", "多行备注里有, 逗号和 \"引号\"", "3"));
        failures += expect(",", List.of("", ""));
        failures += expect("\"\",\"\"", List.of("", ""));

        String csv = "id,name,comment\n"
                + "1,Alice,\"likes \"\"tea\"\", not coffee\"\n"
                + "2,Bob,plain\n"
                + "3,\"Carol \"\"CJ\"\" Jones\",\"\"\n";
        try {
            List<Map<String, String>> rows = CsvTable.read(csv);
            if (rows.size() != 3
                    || !"likes \"tea\", not coffee".equals(rows.get(0).get("comment"))
                    || !"Carol \"CJ\" Jones".equals(rows.get(2).get("name"))
                    || !"".equals(rows.get(2).get("comment"))) {
                System.out.println("FAIL CsvTable.read gave " + rows);
                failures++;
            }
        } catch (RuntimeException e) {
            System.out.println("FAIL CsvTable.read threw " + e);
            failures++;
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expect(String line, List<String> expected) {
        try {
            List<String> actual = CsvLineParser.parse(line);
            if (!actual.equals(expected)) {
                System.out.printf("FAIL parse(%s) = %s, expected %s%n", line, actual, expected);
                return 1;
            }
            return 0;
        } catch (RuntimeException e) {
            System.out.printf("FAIL parse(%s) threw %s%n", line, e);
            return 1;
        }
    }
}

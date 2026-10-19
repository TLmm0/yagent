import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 第一行是表头，之后每行一条记录，按表头转成 Map。 */
public final class CsvTable {

    private CsvTable() {
    }

    public static List<Map<String, String>> read(String text) {
        List<String> lines = text.lines().filter(l -> !l.isEmpty()).toList();
        if (lines.isEmpty()) {
            return List.of();
        }
        List<String> header = CsvLineParser.parse(lines.get(0));
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            List<String> values = CsvLineParser.parse(lines.get(i));
            if (values.size() != header.size()) {
                throw new IllegalArgumentException("line " + (i + 1) + " has " + values.size()
                        + " fields, header has " + header.size());
            }
            Map<String, String> row = new LinkedHashMap<>();
            for (int c = 0; c < header.size(); c++) {
                row.put(header.get(c), values.get(c));
            }
            rows.add(row);
        }
        return rows;
    }
}

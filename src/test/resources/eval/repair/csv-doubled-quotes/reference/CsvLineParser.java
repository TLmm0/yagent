import java.util.ArrayList;
import java.util.List;

/**
 * 解析一行 CSV（RFC 4180 的单行子集）：
 * <ul>
 *   <li>逗号分隔，空字段保留</li>
 *   <li>字段可以用双引号包起来，引号里的逗号是普通字符</li>
 *   <li>引号字段里连续两个双引号 {@code ""} 表示一个字面的双引号</li>
 * </ul>
 */
public final class CsvLineParser {

    private CsvLineParser() {
    }

    public static List<String> parse(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    // 引号里紧跟着的第二个引号是转义，代表一个字面引号；单个引号才是字段结束
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                fields.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (quoted) {
            throw new IllegalArgumentException("unterminated quoted field: " + line);
        }
        fields.add(current.toString());
        return fields;
    }
}

import java.util.ArrayList;
import java.util.List;

/** 极简 CSV 单行拆分（不处理引号转义）。 */
public final class CsvSplit {

    private CsvSplit() {
    }

    /**
     * 按逗号拆分一行，保留空字段。
     *
     * <ul>
     *   <li>null 或空串返回空列表</li>
     *   <li>"a,b" 返回 [a, b]</li>
     *   <li>"a,,b" 返回 [a, , b]，中间的空字段要保留</li>
     *   <li>"a," 返回 [a, ]，末尾的空字段也要保留</li>
     *   <li>"," 返回 [, ]，即两个空字段</li>
     * </ul>
     */
    public static List<String> split(String line) {
        List<String> fields = new ArrayList<>();
        for (String part : line.split(",")) {
            if (!part.isEmpty()) {
                fields.add(part);
            }
        }
        return fields;
    }
}

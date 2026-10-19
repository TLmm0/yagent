import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 词频统计。 */
public final class WordCounter {

    private WordCounter() {
    }

    public static Map<String, Integer> count(String text) {
        Map<String, Integer> counts = new HashMap<>();
        for (String token : Tokenizer.tokenize(text)) {
            counts.merge(token, 1, Integer::sum);
        }
        return counts;
    }

    /** 出现次数最多的 k 个词；次数相同按字母序。 */
    public static List<String> top(String text, int k) {
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(count(text).entrySet());
        entries.sort((a, b) -> b.getValue().equals(a.getValue())
                ? a.getKey().compareTo(b.getKey())
                : b.getValue() - a.getValue());
        List<String> result = new ArrayList<>();
        for (int i = 0; i < Math.min(k, entries.size()); i++) {
            result.add(entries.get(i).getKey());
        }
        return result;
    }
}

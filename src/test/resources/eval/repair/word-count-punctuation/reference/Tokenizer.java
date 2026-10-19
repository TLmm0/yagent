import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 分词：凡是「不是字母也不是数字」的字符都当分隔符（空格、标点、换行……），
 * 结果一律转成小写，丢掉空串。所以 "Hello, hello!" 得到 [hello, hello]。
 */
public final class Tokenizer {

    private Tokenizer() {
    }

    public static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null) {
            return tokens;
        }
        for (String part : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (!part.isEmpty()) {
                tokens.add(part);
            }
        }
        return tokens;
    }
}

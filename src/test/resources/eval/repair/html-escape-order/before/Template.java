import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 极简模板：{{name}} 换成转义后的变量值，未知变量换成空串。 */
public final class Template {

    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*}}");

    private final String source;

    public Template(String source) {
        this.source = source;
    }

    public String render(Map<String, String> values) {
        Matcher matcher = VARIABLE.matcher(source);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = HtmlEscaper.escape(values.get(matcher.group(1)));
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }
}

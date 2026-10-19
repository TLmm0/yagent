/**
 * 把文本转成可以安全放进 HTML 正文和属性值的形式：
 * {@code & < > " '} 分别变成 {@code &amp; &lt; &gt; &quot; &#39;}，其他字符原样保留。
 * 每个字符只转义一次。
 */
public final class HtmlEscaper {

    private HtmlEscaper() {
    }

    public static String escape(String text) {
        if (text == null) {
            return "";
        }
        // & 必须第一个换：放在后面的话，前面生成的 &lt; 里的 & 会被再转义一次
        return text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/** 整数四则运算。除法向零取整（同 Java 的 long 除法）。 */
public final class Calculator {

    private Calculator() {
    }

    public static long evaluate(String expression) {
        List<String> postfix = Parser.toPostfix(Lexer.tokenize(expression));
        Deque<Long> stack = new ArrayDeque<>();
        for (String token : postfix) {
            if (Character.isDigit(token.charAt(0))) {
                stack.push(Long.parseLong(token));
                continue;
            }
            long right = stack.pop();
            long left = stack.pop();
            stack.push(switch (token) {
                case "+" -> left + right;
                case "-" -> left - right;
                case "*" -> left * right;
                case "/" -> left / right;
                default -> throw new IllegalStateException("unknown operator " + token);
            });
        }
        if (stack.size() != 1) {
            throw new IllegalArgumentException("malformed expression: " + expression);
        }
        return stack.pop();
    }
}

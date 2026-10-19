import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

/**
 * 调度场算法：中缀记号 → 后缀（逆波兰）记号。
 * 乘除优先于加减；同一优先级的运算符<b>从左往右</b>结合，即 a - b - c = (a - b) - c。
 */
public final class Parser {

    private static final Map<String, Integer> PRECEDENCE = Map.of("+", 1, "-", 1, "*", 2, "/", 2);

    private Parser() {
    }

    public static List<String> toPostfix(List<String> tokens) {
        List<String> output = new ArrayList<>();
        Deque<String> operators = new ArrayDeque<>();
        for (String token : tokens) {
            if (Character.isDigit(token.charAt(0))) {
                output.add(token);
            } else if (token.equals("(")) {
                operators.push(token);
            } else if (token.equals(")")) {
                while (!operators.isEmpty() && !operators.peek().equals("(")) {
                    output.add(operators.pop());
                }
                if (operators.isEmpty()) {
                    throw new IllegalArgumentException("unbalanced ')'");
                }
                operators.pop();
            } else {
                while (!operators.isEmpty() && !operators.peek().equals("(")
                        && PRECEDENCE.get(operators.peek()) >= PRECEDENCE.get(token)) {
                    output.add(operators.pop());
                }
                operators.push(token);
            }
        }
        while (!operators.isEmpty()) {
            String op = operators.pop();
            if (op.equals("(")) {
                throw new IllegalArgumentException("unbalanced '('");
            }
            output.add(op);
        }
        return output;
    }
}

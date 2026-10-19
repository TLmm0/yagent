import java.util.ArrayList;
import java.util.List;

/**
 * 注册表单校验。按 name → email → phone 的顺序检查，每个字段最多报一条错误，全部字段都查完再返回。
 * <ul>
 *   <li>name：必填，最长 20 个字符</li>
 *   <li>email：必填，最长 64 个字符；格式要求——整体不含空白，恰好一个 {@code @}，
 *       {@code @} 前后都不能为空，{@code @} 后面的部分至少含一个点，且点不能在这部分的开头或结尾</li>
 *   <li>phone：选填；填了就必须是 11 位数字且以 1 开头</li>
 * </ul>
 * 同一字段同时违反多条时，按 REQUIRED → TOO_LONG → 格式错误 的顺序只报第一条。
 */
public final class SignupValidator {

    private SignupValidator() {
    }

    public static List<FieldError> validate(SignupForm form) {
        List<FieldError> errors = new ArrayList<>();

        if (isBlank(form.name())) {
            errors.add(new FieldError("name", ErrorCode.REQUIRED));
        } else if (form.name().length() > 20) {
            errors.add(new FieldError("name", ErrorCode.TOO_LONG));
        }

        if (isBlank(form.email())) {
            errors.add(new FieldError("email", ErrorCode.REQUIRED));
        } else if (form.email().length() > 64) {
            errors.add(new FieldError("email", ErrorCode.TOO_LONG));
        } else if (!isValidEmail(form.email())) {
            errors.add(new FieldError("email", ErrorCode.INVALID_EMAIL));
        }

        if (!isBlank(form.phone()) && !form.phone().matches("1[0-9]{10}")) {
            errors.add(new FieldError("phone", ErrorCode.INVALID_PHONE));
        }
        return errors;
    }

    static boolean isValidEmail(String email) {
        if (!email.equals(email.strip()) || email.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        int at = email.indexOf('@');
        if (at <= 0 || at != email.lastIndexOf('@') || at == email.length() - 1) {
            return false;
        }
        String domain = email.substring(at + 1);
        return domain.contains(".") && !domain.startsWith(".") && !domain.endsWith(".");
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

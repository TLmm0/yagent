import java.util.List;

public final class SignupCheck {

    public static void main(String[] args) {
        int failures = 0;
        String ok = "ann@example.com";

        String[] goodEmails = {"ann@example.com", "a.b+tag@mail.example.cn", "x@y.z", "first_last@sub.domain.org", "UPPER@EXAMPLE.COM"};
        for (String email : goodEmails) {
            failures += expect(new SignupForm("Ann", email, null), List.of());
        }

        String[] badEmails = {"plainaddress", "@example.com", "ann@", "ann@@example.com", "a@b@example.com",
                "ann@examplecom", "ann@.example.com", "ann@example.", "ann @example.com", "ann@exa mple.com",
                "ann@example.com ", "\tann@example.com"};
        for (String email : badEmails) {
            failures += expect(new SignupForm("Ann", email, null), List.of(new FieldError("email", ErrorCode.INVALID_EMAIL)));
        }

        failures += expect(new SignupForm("Ann", "", null), List.of(new FieldError("email", ErrorCode.REQUIRED)));
        failures += expect(new SignupForm("Ann", "   ", null), List.of(new FieldError("email", ErrorCode.REQUIRED)));
        failures += expect(new SignupForm("Ann", null, null), List.of(new FieldError("email", ErrorCode.REQUIRED)));
        String longLocal = "a".repeat(60) + "@example.com";
        failures += expect(new SignupForm("Ann", longLocal, null), List.of(new FieldError("email", ErrorCode.TOO_LONG)));
        String longAndBad = "a".repeat(70);
        failures += expect(new SignupForm("Ann", longAndBad, null), List.of(new FieldError("email", ErrorCode.TOO_LONG)));

        failures += expect(new SignupForm("", "bad", "123"), List.of(
                new FieldError("name", ErrorCode.REQUIRED),
                new FieldError("email", ErrorCode.INVALID_EMAIL),
                new FieldError("phone", ErrorCode.INVALID_PHONE)));
        failures += expect(new SignupForm("Ann", ok, "13800138000"), List.of());
        failures += expect(new SignupForm("Ann", ok, ""), List.of());
        failures += expect(new SignupForm("名字很长很长很长很长很长很长很长很长很长很长很长", ok, null),
                List.of(new FieldError("name", ErrorCode.TOO_LONG)));

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " case(s)");
            System.exit(1);
        }
        System.out.println("OK");
    }

    private static int expect(SignupForm form, List<FieldError> expected) {
        List<FieldError> actual;
        try {
            actual = SignupValidator.validate(form);
        } catch (RuntimeException e) {
            System.out.printf("FAIL validate(%s) threw %s%n", form, e);
            return 1;
        }
        if (!actual.equals(expected)) {
            System.out.printf("FAIL validate(%s) = %s, expected %s%n", form, actual, expected);
            return 1;
        }
        return 0;
    }
}

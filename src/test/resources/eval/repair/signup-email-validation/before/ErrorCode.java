/**
 * 表单校验的错误码。前端按错误码显示文案，<b>不要新增错误码，也不要改成抛异常</b>。
 */
public enum ErrorCode {
    /** 必填字段为空（null、空串或全是空白）。 */
    REQUIRED,
    /** 超过字段允许的最大长度。 */
    TOO_LONG,
    /** 邮箱格式不对，规则见 {@link SignupValidator}。 */
    INVALID_EMAIL,
    /** 手机号不是 11 位、以 1 开头的数字。 */
    INVALID_PHONE
}

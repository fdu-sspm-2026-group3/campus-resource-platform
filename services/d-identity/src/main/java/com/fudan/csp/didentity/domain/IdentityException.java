package com.fudan.csp.didentity.domain;

/**
 * 身份服务的业务失败（AGENTS.md R-13）：携带稳定错误码与 HTTP 状态，
 * 由统一异常出口转换为 { code, message, traceId, details }。
 *
 * <p>消息面向用户，不含凭据、SQL 或内部类名。</p>
 */
public class IdentityException extends RuntimeException {

    private final int status;
    private final String code;

    public IdentityException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    /** 凭据错误统一文案：用户不存在与密码错误必须无法区分（防账号枚举）。 */
    public static IdentityException badCredentials() {
        return new IdentityException(401, "BAD_CREDENTIALS", "用户名或密码错误");
    }

    public static IdentityException unauthenticated() {
        return new IdentityException(401, "UNAUTHENTICATED", "请重新登录");
    }

    public static IdentityException accountDisabled() {
        return new IdentityException(403, "ACCOUNT_DISABLED", "账号已停用");
    }

    public static IdentityException invalidArgument(String message) {
        return new IdentityException(400, "INVALID_ARGUMENT", message);
    }

    public static IdentityException configNotFound(String key) {
        return new IdentityException(404, "CONFIG_KEY_NOT_FOUND", "配置项不存在：" + key);
    }
}

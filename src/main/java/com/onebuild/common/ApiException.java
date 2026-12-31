package com.onebuild.common;

import java.util.Map;

public class ApiException extends RuntimeException {

    private final int httpStatus;
    private final String code;
    private final transient Object data;

    /**
     * 语义码到响应 int code 的映射。
     *
     * 编号来源：changes.md R1 契约，成功 0、HTTP 类 3 位、自定义业务码 4 位。
     *
     * @see com.onebuild.common.ApiResponse#code()
     */
    private static final Map<String, Integer> CODE_INT_MAP = Map.ofEntries(
            Map.entry("BAD_REQUEST", 400),
            Map.entry("UNAUTHORIZED", 401),
            Map.entry("FORBIDDEN", 403),
            Map.entry("NOT_FOUND", 404),
            Map.entry("PROJECT_BUSY", 4001),
            Map.entry("NAME_EXISTS", 4002),
            Map.entry("REPO_EXISTS", 4003),
            Map.entry("CREDENTIAL_IN_USE", 4004),
            Map.entry("CONFIG_EXISTS", 4005),
            Map.entry("CONFIG_IN_USE", 4006),
            Map.entry("KEY_EXISTS", 4007),
            Map.entry("KEY_IN_USE", 4008),
            Map.entry("ENVIRONMENT_IN_USE", 4009),
            Map.entry("RESTORE_CONFLICT", 4010),
            Map.entry("BAD_CREDENTIALS", 4011),
            Map.entry("LOGIN_LOCKED", 4012),
            Map.entry("RULE_EXISTS", 4013),
            Map.entry("PROJECT_QUEUE_FULL", 4014));

    public ApiException(int httpStatus, String code, String message) {
        this(httpStatus, code, message, null);
    }

    public ApiException(int httpStatus, String code, String message, Object data) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
        this.data = data;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public String getCode() {
        return code;
    }

    /**
     * 返回响应体使用的 int code。
     *
     * 已登记语义码按映射返回，HTTP 类为 3 位、业务类为 4 位；未登记码回退 httpStatus。
     *
     * @return 响应 code
     * @see #CODE_INT_MAP
     */
    public int getCodeInt() {
        return CODE_INT_MAP.getOrDefault(code, httpStatus);
    }

    public Object getData() {
        return data;
    }

    public static ApiException badRequest(String message) {
        return new ApiException(400, "BAD_REQUEST", message);
    }

    public static ApiException unauthorized(String message) {
        return new ApiException(401, "UNAUTHORIZED", message);
    }

    public static ApiException forbidden(String message) {
        return new ApiException(403, "FORBIDDEN", message);
    }

    public static ApiException notFound(String message) {
        return new ApiException(404, "NOT_FOUND", message);
    }

    public static ApiException conflict(String code, String message, Object data) {
        return new ApiException(409, code, message, data);
    }
}

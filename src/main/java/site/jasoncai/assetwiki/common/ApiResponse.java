package site.jasoncai.assetwiki.common;

import org.slf4j.MDC;

/** 统一响应结构，附带 traceId 与本次请求 SQL 条数，便于观测与集成测试断言。 */
public record ApiResponse<T>(
        int code,
        String message,
        T data,
        String traceId,
        int sqlCount
) {
    public static <T> ApiResponse<T> ok(T data) {
        String trace = MDC.get("traceId");
        return new ApiResponse<>(0, "OK", data, trace != null ? trace : "", SqlCountHolder.getCount());
    }

    public static <T> ApiResponse<T> error(int code, String message) {
        String trace = MDC.get("traceId");
        return new ApiResponse<>(code, message, null, trace != null ? trace : "", SqlCountHolder.getCount());
    }
}

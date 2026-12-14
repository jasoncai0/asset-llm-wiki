package site.jasoncai.assetwiki.common;

import org.slf4j.MDC;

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

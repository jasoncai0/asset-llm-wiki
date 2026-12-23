package site.jasoncai.assetwiki.common;

/** 全局错误码定义：业务码前 3 位对应 HTTP 状态码语义，便于前端区分错误类型。 */
public enum ErrorCode {
    BAD_REQUEST(40001, "Invalid request parameter"),
    UNAUTHORIZED(40101, "Unauthenticated request"),
    FORBIDDEN(40301, "Permission denied on target asset tree node"),
    NOT_FOUND(40401, "Target asset node not found"),
    CONFLICT_VERSION(40901, "Optimistic lock version conflict, please retry"),
    UPSTREAM_UNHEALTHY(40902, "Upstream referenced asset is conflicted, expired, or quarantined"),
    LLM_PROVIDER_ERROR(50201, "LLM provider call failed or API key missing"),
    INTERNAL_ERROR(50001, "Internal server error");

    private final int code;
    private final String defaultMessage;

    ErrorCode(int code, String defaultMessage) {
        this.code = code;
        this.defaultMessage = defaultMessage;
    }

    public int getCode() {
        return code;
    }

    public String getDefaultMessage() {
        return defaultMessage;
    }
}

package site.jasoncai.assetwiki.domain;

/** 编译状态枚举：PENDING_COMPILE(待编译)、ACTIVE_VERIFIED(已编译验证)、STALE(上游变更待重编)、CONFLICT_DETECTED(检测到冲突)。 */
public enum CompileStatus {
    PENDING_COMPILE(1, "PENDING_COMPILE", "待编译"),
    ACTIVE_VERIFIED(2, "ACTIVE_VERIFIED", "已编译验证"),
    STALE(3, "STALE", "上游变更待重编"),
    CONFLICT_DETECTED(4, "CONFLICT_DETECTED", "检测到事实冲突");

    private final int code;
    private final String nameCode;
    private final String label;

    CompileStatus(int code, String nameCode, String label) {
        this.code = code;
        this.nameCode = nameCode;
        this.label = label;
    }

    public int getCode() {
        return code;
    }

    public String getNameCode() {
        return nameCode;
    }

    public String getLabel() {
        return label;
    }

    public static CompileStatus fromCode(int code) {
        for (CompileStatus s : values()) {
            if (s.code == code) {
                return s;
            }
        }
        return PENDING_COMPILE;
    }
}

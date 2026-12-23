package site.jasoncai.assetwiki.domain;

/**
 * 资产正交新鲜度状态：与 compile_status（编译技术态）正交解耦，管理有效期、复核周期、替代与隔离状态。
 */
public enum FreshnessStatus {
    FRESH(1, "FRESH", "新鲜有效"),
    DUE_FOR_REVIEW(2, "DUE_FOR_REVIEW", "待复核"),
    EXPIRED(3, "EXPIRED", "已过期"),
    SUPERSEDED(4, "SUPERSEDED", "已被新版替代"),
    QUARANTINED(5, "QUARANTINED", "已隔离封禁");

    private final int code;
    private final String nameCode;
    private final String label;

    FreshnessStatus(int code, String nameCode, String label) {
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

    public static FreshnessStatus fromCode(Integer code) {
        if (code == null) {
            return FRESH;
        }
        for (FreshnessStatus s : values()) {
            if (s.code == code) {
                return s;
            }
        }
        return FRESH;
    }
}

package site.jasoncai.assetwiki.domain;

/** 治理问题类型枚举：FACT_CONTRADICTION(1)、UPSTREAM_STALE(2)、ORPHAN_ASSET(3)、BROKEN_LINK(4)。 */
public enum LintIssueType {
    FACT_CONTRADICTION(1, "FACT_CONTRADICTION", "事实/参数冲突"),
    UPSTREAM_STALE(2, "UPSTREAM_STALE", "上游变更致陈旧"),
    ORPHAN_ASSET(3, "ORPHAN_ASSET", "孤儿资产节点"),
    BROKEN_LINK(4, "BROKEN_LINK", "失效引用断链");

    private final int code;
    private final String nameCode;
    private final String label;

    LintIssueType(int code, String nameCode, String label) {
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

    public static LintIssueType fromCode(int code) {
        for (LintIssueType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        return ORPHAN_ASSET;
    }
}

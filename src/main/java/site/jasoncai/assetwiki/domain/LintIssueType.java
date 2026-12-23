package site.jasoncai.assetwiki.domain;

/** 治理问题类型枚举：覆盖编译冲突、多跳陈旧、图谱结构、时效到期、编译漂移与回写污染。 */
public enum LintIssueType {
    FACT_CONTRADICTION(1, "FACT_CONTRADICTION", "事实/参数冲突"),
    UPSTREAM_STALE(2, "UPSTREAM_STALE", "上游变更致陈旧"),
    ORPHAN_ASSET(3, "ORPHAN_ASSET", "孤儿资产节点"),
    BROKEN_LINK(4, "BROKEN_LINK", "失效引用断链"),
    EXPIRED_ASSET(5, "EXPIRED_ASSET", "超过有效期已过期"),
    REVIEW_OVERDUE(6, "REVIEW_OVERDUE", "超期未复核"),
    COMPILER_DRIFT(7, "COMPILER_DRIFT", "编译产物与原文/版本脱节"),
    ZOMBIE_ARTIFACT(8, "ZOMBIE_ARTIFACT", "长期零访问僵尸草稿"),
    STALE_DERIVATION(9, "STALE_DERIVATION", "基于不健康上游派生的回写产物");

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

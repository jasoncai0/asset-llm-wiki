package site.jasoncai.assetwiki.domain;

/** 关系边类型枚举：REFERENCES(引用)、DERIVED_FROM(产物衍生自)、CONTRADICTS(事实冲突)、SUPERSEDES(版本替代)。 */
public enum LinkType {
    REFERENCES(1, "REFERENCES", "引用关联"),
    DERIVED_FROM(2, "DERIVED_FROM", "产物衍生自"),
    CONTRADICTS(3, "CONTRADICTS", "事实冲突"),
    SUPERSEDES(4, "SUPERSEDES", "版本替代");

    private final int code;
    private final String nameCode;
    private final String label;

    LinkType(int code, String nameCode, String label) {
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

    public static LinkType fromCode(int code) {
        for (LinkType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        return REFERENCES;
    }
}

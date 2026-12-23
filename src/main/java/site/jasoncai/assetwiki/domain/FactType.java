package site.jasoncai.assetwiki.domain;

/** 结构化事实声明类型枚举：打破对色值字段的强绑定，支持多品类事实 Grounding 与跨版本比对。 */
public enum FactType {
    COLOR_HEX(1, "COLOR_HEX", "十六进制色值"),
    NUMERIC_SPEC(2, "NUMERIC_SPEC", "带单位数值规格"),
    DATE_RULE(3, "DATE_RULE", "日期与时效条款"),
    FORBIDDEN_TERM(4, "FORBIDDEN_TERM", "禁用词与红线约束"),
    KEY_VALUE(5, "KEY_VALUE", "通用键值事实");

    private final int code;
    private final String nameCode;
    private final String label;

    FactType(int code, String nameCode, String label) {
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

    public static FactType fromCode(int code) {
        for (FactType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        return KEY_VALUE;
    }
}

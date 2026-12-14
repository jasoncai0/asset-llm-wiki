package site.jasoncai.assetwiki.domain;

/** 资产类型枚举：code 为数据库落库值，未知值降级为 WIKI_CONCEPT。 */
public enum AssetType {
    SPACE(1, "SPACE", "空间目录"),
    BRAND_SPEC(2, "BRAND_SPEC", "品牌规范"),
    CHARACTER(3, "CHARACTER", "IP角色设定"),
    PRODUCT(4, "PRODUCT", "产品档案"),
    MATERIAL(5, "MATERIAL", "创意素材"),
    WIKI_CONCEPT(6, "WIKI_CONCEPT", "编译概念页"),
    AGENT_ARTIFACT(7, "AGENT_ARTIFACT", "Agent回写产物");

    private final int code;
    private final String nameCode;
    private final String label;

    AssetType(int code, String nameCode, String label) {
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

    public static AssetType fromCode(int code) {
        for (AssetType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        return WIKI_CONCEPT;
    }
}

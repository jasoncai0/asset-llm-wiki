package site.jasoncai.assetwiki.domain;

/**
 * 资产关系边类型：source -> target 的有向语义。
 * <p>数据库落库值见 {@code code}，API/LLM 使用 {@code nameCode}，界面展示 {@code label}。
 * 同一对节点可以同时存在多种类型，唯一键包含 link_type。</p>
 */
public enum LinkType {
    /** 引用：source 在正文或语义上引用 target，是最普通的关联。 */
    REFERENCES(1, "REFERENCES", "引用关联"),
    /** 衍生自：source 的内容或产物由 target 派生，通常指向来源资产。 */
    DERIVED_FROM(2, "DERIVED_FROM", "产物衍生自"),
    /** 事实冲突：source 与 target 在同一结构化事实上取值不一致，例如同类型品牌规范主色不同。 */
    CONTRADICTS(3, "CONTRADICTS", "事实冲突"),
    /** 版本替代：source 是新版，target 是被替代的旧版。 */
    SUPERSEDES(4, "SUPERSEDES", "版本替代");

    /** 数据库落库编码，写入 asset_wiki_link.link_type。 */
    private final int code;
    /** API 与 LLM 使用的稳定名称，不随展示文案变化。 */
    private final String nameCode;
    /** 中文展示名，仅用于界面和日志。 */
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

    /** 按 API 传入的名称解析，无法识别时返回 null，由调用方决定是否拒绝。 */
    public static LinkType fromNameCode(String nameCode) {
        if (nameCode == null || nameCode.isBlank()) {
            return null;
        }
        String normalized = nameCode.trim();
        for (LinkType t : values()) {
            if (t.nameCode.equalsIgnoreCase(normalized)) {
                return t;
            }
        }
        return null;
    }
}

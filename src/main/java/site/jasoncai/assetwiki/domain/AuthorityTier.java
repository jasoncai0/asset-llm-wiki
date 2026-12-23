package site.jasoncai.assetwiki.domain;

/**
 * 资产权威分层：打破「权威规范」与「Agent 自动回写草稿」平权，阻断回声室自污染。
 */
public enum AuthorityTier {
    CANONICAL(1, "CANONICAL", "权威事实源"),
    VERIFIED_DERIVED(2, "VERIFIED_DERIVED", "已核验派生资产"),
    DRAFT_ARTIFACT(3, "DRAFT_ARTIFACT", "隔离草稿产物"),
    SUPERSEDED_ARCHIVE(4, "SUPERSEDED_ARCHIVE", "已替代历史归档");

    private final int code;
    private final String nameCode;
    private final String label;

    AuthorityTier(int code, String nameCode, String label) {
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

    public static AuthorityTier fromCode(Integer code) {
        if (code == null) {
            return VERIFIED_DERIVED;
        }
        for (AuthorityTier t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        return VERIFIED_DERIVED;
    }

    public static AuthorityTier defaultForAssetType(int assetTypeCode) {
        if (assetTypeCode == AssetType.BRAND_SPEC.getCode()) {
            return CANONICAL;
        }
        if (assetTypeCode == AssetType.AGENT_ARTIFACT.getCode()) {
            return DRAFT_ARTIFACT;
        }
        return VERIFIED_DERIVED;
    }
}

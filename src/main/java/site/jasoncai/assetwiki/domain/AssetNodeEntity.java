package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/**
 * 对应 asset_node：资产树主表（L0）。
 * 节点通过 parent_id + materialized_path 组成树，slug 在租户内唯一；
 * 大文本不放在本表，分别落到 asset_node_content 与 asset_raw_source。
 */
public class AssetNodeEntity {
    /** 节点主键，自增。 */
    private Long id;
    /** 租户ID；所有查询必须带租户隔离。 */
    private Long tenantId;
    /** 父节点ID，0=根节点；与 materializedPath 同源。 */
    private Long parentId;
    /** 物化路径，如 /1/2/45/；用于子树前缀查询和权限继承。 */
    private String materializedPath;
    /** 树深度，根节点为 0。 */
    private Integer depth;
    /** 资产类型，取值见 {@link AssetType}：1=SPACE，2=BRAND_SPEC，3=CHARACTER，4=PRODUCT，5=MATERIAL，6=WIKI_CONCEPT，7=AGENT_ARTIFACT。 */
    private Integer assetType;
    /** 编译状态，取值见 {@link CompileStatus}：1=待编译，2=已编译验证，3=上游变更待重编，4=检测到事实冲突。 */
    private Integer compileStatus;
    /** 权威分层，取值见 {@link AuthorityTier}：1=权威源，2=已核验派生，3=隔离草稿，4=已替代归档。 */
    private Integer authorityTier;
    /** 正交新鲜度状态，取值见 {@link FreshnessStatus}：1=新鲜有效，2=待复核，3=已过期，4=已被替代，5=已隔离。 */
    private Integer freshnessStatus;
    /** 租户内稳定唯一标识；用于入库幂等、人工引用和 [[slug]]，不含路径。 */
    private String slug;
    /** 资产展示标题。 */
    private String title;
    /** L0 目录摘要，发现层只读此字段，最长512字符。 */
    private String l0Summary;
    /** 从原文提取的主色十六进制，如 #0044CC；无则为空，用于同类型品牌规范的主色冲突判定。 */
    private String primaryColorHex;
    /** 规范化 L1 与核心事实的 SHA-256 指纹，用于判断上游是否发生实质变更。 */
    private String factFingerprint;
    /** 最新原始资料ID（asset_raw_source.id）；0=无原文，目录或纯产物。 */
    private Long latestRawId;
    /** 已被替代时指向最新替代节点ID；0=未被替代。 */
    private Long supersededByNodeId;
    /** UTC 生效起始时间，NULL 表示立即生效。 */
    private LocalDateTime validFrom;
    /** UTC 失效时间，NULL 表示长期有效。 */
    private LocalDateTime validUntil;
    /** 定期复核周期（天），0 表示不触发定期复核。 */
    private Integer reviewIntervalDays;
    /** UTC 最后编译通过或人工复核确认时间。 */
    private LocalDateTime lastVerifiedAt;
    /** UTC 下次应复核时间。 */
    private LocalDateTime nextReviewAt;
    /** UTC 上次自动自愈重编时间（冷却窗口判定）。 */
    private LocalDateTime lastAutoRecompiledAt;
    /** L0 摘要预估 token 数。 */
    private Integer tokenEstimateL0;
    /** L1 大纲预估 token 数。 */
    private Integer tokenEstimateL1;
    /** L2 编译全文预估 token 数。 */
    private Integer tokenEstimateL2;
    /** 乐观锁版本号；更新时 WHERE version=?，成功后 +1。 */
    private Integer version;
    /** 软删除时间：0=有效，>0=删除时刻（epoch millis）；参与唯一键。 */
    private Long deletedAt;
    /** 创建者：system/compiler:&lt;provider&gt;/user:&lt;principal&gt;。 */
    private String createdBy;
    /** 最后更新者：system/compiler:&lt;provider&gt;/user:&lt;principal&gt;。 */
    private String updatedBy;
    /** UTC 创建时间。 */
    private LocalDateTime createdAt;
    /** UTC 最后更新时间，更新时自动刷新。 */
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getParentId() { return parentId; }
    public void setParentId(Long parentId) { this.parentId = parentId; }
    public String getMaterializedPath() { return materializedPath; }
    public void setMaterializedPath(String materializedPath) { this.materializedPath = materializedPath; }
    public Integer getDepth() { return depth; }
    public void setDepth(Integer depth) { this.depth = depth; }
    public Integer getAssetType() { return assetType; }
    public void setAssetType(Integer assetType) { this.assetType = assetType; }
    public Integer getCompileStatus() { return compileStatus; }
    public void setCompileStatus(Integer compileStatus) { this.compileStatus = compileStatus; }
    public String getSlug() { return slug; }
    public void setSlug(String slug) { this.slug = slug; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getL0Summary() { return l0Summary; }
    public void setL0Summary(String l0Summary) { this.l0Summary = l0Summary; }
    public String getPrimaryColorHex() { return primaryColorHex; }
    public void setPrimaryColorHex(String primaryColorHex) { this.primaryColorHex = primaryColorHex; }
    public Long getLatestRawId() { return latestRawId; }
    public void setLatestRawId(Long latestRawId) { this.latestRawId = latestRawId; }
    public Integer getTokenEstimateL0() { return tokenEstimateL0; }
    public void setTokenEstimateL0(Integer tokenEstimateL0) { this.tokenEstimateL0 = tokenEstimateL0; }
    public Integer getTokenEstimateL1() { return tokenEstimateL1; }
    public void setTokenEstimateL1(Integer tokenEstimateL1) { this.tokenEstimateL1 = tokenEstimateL1; }
    public Integer getTokenEstimateL2() { return tokenEstimateL2; }
    public void setTokenEstimateL2(Integer tokenEstimateL2) { this.tokenEstimateL2 = tokenEstimateL2; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
    public Long getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Long deletedAt) { this.deletedAt = deletedAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Integer getAuthorityTier() { return authorityTier; }
    public void setAuthorityTier(Integer authorityTier) { this.authorityTier = authorityTier; }
    public Integer getFreshnessStatus() { return freshnessStatus; }
    public void setFreshnessStatus(Integer freshnessStatus) { this.freshnessStatus = freshnessStatus; }
    public String getFactFingerprint() { return factFingerprint; }
    public void setFactFingerprint(String factFingerprint) { this.factFingerprint = factFingerprint; }
    public Long getSupersededByNodeId() { return supersededByNodeId; }
    public void setSupersededByNodeId(Long supersededByNodeId) { this.supersededByNodeId = supersededByNodeId; }
    public LocalDateTime getValidFrom() { return validFrom; }
    public void setValidFrom(LocalDateTime validFrom) { this.validFrom = validFrom; }
    public LocalDateTime getValidUntil() { return validUntil; }
    public void setValidUntil(LocalDateTime validUntil) { this.validUntil = validUntil; }
    public Integer getReviewIntervalDays() { return reviewIntervalDays; }
    public void setReviewIntervalDays(Integer reviewIntervalDays) { this.reviewIntervalDays = reviewIntervalDays; }
    public LocalDateTime getLastVerifiedAt() { return lastVerifiedAt; }
    public void setLastVerifiedAt(LocalDateTime lastVerifiedAt) { this.lastVerifiedAt = lastVerifiedAt; }
    public LocalDateTime getNextReviewAt() { return nextReviewAt; }
    public void setNextReviewAt(LocalDateTime nextReviewAt) { this.nextReviewAt = nextReviewAt; }
    public LocalDateTime getLastAutoRecompiledAt() { return lastAutoRecompiledAt; }
    public void setLastAutoRecompiledAt(LocalDateTime lastAutoRecompiledAt) { this.lastAutoRecompiledAt = lastAutoRecompiledAt; }
}

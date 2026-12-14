package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_node：资产树主表，materialized_path 表示物化路径（如 /1/2/），slug 在租户内唯一。 */
public class AssetNodeEntity {
    private Long id;
    private Long tenantId;
    private Long parentId;
    private String materializedPath;
    private Integer depth;
    private Integer assetType;
    private Integer compileStatus;
    private String slug;
    private String title;
    private String l0Summary;
    private String primaryColorHex;
    private Long latestRawId;
    private Integer tokenEstimateL0;
    private Integer tokenEstimateL1;
    private Integer tokenEstimateL2;
    private Integer version;
    private Long deletedAt;
    private String createdBy;
    private String updatedBy;
    private LocalDateTime createdAt;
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
}

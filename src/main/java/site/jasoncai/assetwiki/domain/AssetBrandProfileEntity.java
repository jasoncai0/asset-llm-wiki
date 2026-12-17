package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_brand_profile：品牌卡（identify 锁定后注入的 90-token 精选身份卡）。 */
public class AssetBrandProfileEntity {
    private Long nodeId;
    private Long tenantId;
    private String cardText;
    private Integer cardTokenEstimate;
    private String sourceHash;
    private String embeddingModel;
    private Integer embeddingDim;
    private String embeddedHash;
    private Integer profileVersion;
    private String createdBy;
    private String updatedBy;
    private Integer version;
    private Long deletedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getNodeId() { return nodeId; }
    public void setNodeId(Long nodeId) { this.nodeId = nodeId; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getCardText() { return cardText; }
    public void setCardText(String cardText) { this.cardText = cardText; }
    public Integer getCardTokenEstimate() { return cardTokenEstimate; }
    public void setCardTokenEstimate(Integer cardTokenEstimate) { this.cardTokenEstimate = cardTokenEstimate; }
    public String getSourceHash() { return sourceHash; }
    public void setSourceHash(String sourceHash) { this.sourceHash = sourceHash; }
    public String getEmbeddingModel() { return embeddingModel; }
    public void setEmbeddingModel(String embeddingModel) { this.embeddingModel = embeddingModel; }
    public Integer getEmbeddingDim() { return embeddingDim; }
    public void setEmbeddingDim(Integer embeddingDim) { this.embeddingDim = embeddingDim; }
    public String getEmbeddedHash() { return embeddedHash; }
    public void setEmbeddedHash(String embeddedHash) { this.embeddedHash = embeddedHash; }
    public Integer getProfileVersion() { return profileVersion; }
    public void setProfileVersion(Integer profileVersion) { this.profileVersion = profileVersion; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
    public Long getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Long deletedAt) { this.deletedAt = deletedAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

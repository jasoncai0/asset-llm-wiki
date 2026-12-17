package site.jasoncai.assetwiki.domain;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 对应 asset_alias：别名/字面匹配词典，同名词可属于多个品牌。 */
public class AssetAliasEntity {
    public static final int TARGET_BRAND = 1;
    public static final int TARGET_ASSET = 2;
    public static final int TYPE_MANUAL = 1;
    public static final int TYPE_SEED = 2;
    public static final int TYPE_LLM = 3;
    public static final int TYPE_MINED = 4;
    public static final int STATUS_ACTIVE = 1;
    public static final int STATUS_PENDING_REVIEW = 2;
    public static final int STATUS_REJECTED = 3;

    private Long id;
    private Long tenantId;
    private Long nodeId;
    private Integer targetKind;
    private String normalizedAlias;
    private String displayAlias;
    private Integer aliasType;
    private BigDecimal weight;
    private Integer status;
    private Long sourceLogId;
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
    public Long getNodeId() { return nodeId; }
    public void setNodeId(Long nodeId) { this.nodeId = nodeId; }
    public Integer getTargetKind() { return targetKind; }
    public void setTargetKind(Integer targetKind) { this.targetKind = targetKind; }
    public String getNormalizedAlias() { return normalizedAlias; }
    public void setNormalizedAlias(String normalizedAlias) { this.normalizedAlias = normalizedAlias; }
    public String getDisplayAlias() { return displayAlias; }
    public void setDisplayAlias(String displayAlias) { this.displayAlias = displayAlias; }
    public Integer getAliasType() { return aliasType; }
    public void setAliasType(Integer aliasType) { this.aliasType = aliasType; }
    public BigDecimal getWeight() { return weight; }
    public void setWeight(BigDecimal weight) { this.weight = weight; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }
    public Long getSourceLogId() { return sourceLogId; }
    public void setSourceLogId(Long sourceLogId) { this.sourceLogId = sourceLogId; }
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

package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_fact_claim：从不可变原文抽取并经 Grounding 核验的结构化事实声明。 */
public class AssetFactClaimEntity {
    private Long id;
    private Long tenantId;
    private Long nodeId;
    private Long sourceRawId;
    private Integer factType;
    private String factKey;
    private String factValue;
    private String normalizedValue;
    private String evidenceSpan;
    private Long deletedAt;
    private String createdBy;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getNodeId() { return nodeId; }
    public void setNodeId(Long nodeId) { this.nodeId = nodeId; }
    public Long getSourceRawId() { return sourceRawId; }
    public void setSourceRawId(Long sourceRawId) { this.sourceRawId = sourceRawId; }
    public Integer getFactType() { return factType; }
    public void setFactType(Integer factType) { this.factType = factType; }
    public String getFactKey() { return factKey; }
    public void setFactKey(String factKey) { this.factKey = factKey; }
    public String getFactValue() { return factValue; }
    public void setFactValue(String factValue) { this.factValue = factValue; }
    public String getNormalizedValue() { return normalizedValue; }
    public void setNormalizedValue(String normalizedValue) { this.normalizedValue = normalizedValue; }
    public String getEvidenceSpan() { return evidenceSpan; }
    public void setEvidenceSpan(String evidenceSpan) { this.evidenceSpan = evidenceSpan; }
    public Long getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Long deletedAt) { this.deletedAt = deletedAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

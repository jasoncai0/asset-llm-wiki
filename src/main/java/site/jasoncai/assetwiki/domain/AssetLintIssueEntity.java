package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_lint_issue：治理问题单，issue_status 1=OPEN、2=RESOLVED，关联主节点与相关节点。 */
public class AssetLintIssueEntity {
    private Long id;
    private Long tenantId;
    private Long primaryNodeId;
    private Long relatedNodeId;
    private Long rootCauseNodeId;
    private Integer propagationHop;
    private Integer issueType;
    private Integer severity;
    private Integer issueStatus;
    private String detailMsg;
    private LocalDateTime slaDeadlineAt;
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
    public Long getPrimaryNodeId() { return primaryNodeId; }
    public void setPrimaryNodeId(Long primaryNodeId) { this.primaryNodeId = primaryNodeId; }
    public Long getRelatedNodeId() { return relatedNodeId; }
    public void setRelatedNodeId(Long relatedNodeId) { this.relatedNodeId = relatedNodeId; }
    public Integer getIssueType() { return issueType; }
    public void setIssueType(Integer issueType) { this.issueType = issueType; }
    public Integer getSeverity() { return severity; }
    public void setSeverity(Integer severity) { this.severity = severity; }
    public Integer getIssueStatus() { return issueStatus; }
    public void setIssueStatus(Integer issueStatus) { this.issueStatus = issueStatus; }
    public String getDetailMsg() { return detailMsg; }
    public void setDetailMsg(String detailMsg) { this.detailMsg = detailMsg; }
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
    public Long getRootCauseNodeId() { return rootCauseNodeId; }
    public void setRootCauseNodeId(Long rootCauseNodeId) { this.rootCauseNodeId = rootCauseNodeId; }
    public Integer getPropagationHop() { return propagationHop; }
    public void setPropagationHop(Integer propagationHop) { this.propagationHop = propagationHop; }
    public LocalDateTime getSlaDeadlineAt() { return slaDeadlineAt; }
    public void setSlaDeadlineAt(LocalDateTime slaDeadlineAt) { this.slaDeadlineAt = slaDeadlineAt; }
}

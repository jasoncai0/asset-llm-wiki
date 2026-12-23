package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_health_snapshot：租户知识健康度评分与状态分布快照。 */
public class AssetHealthSnapshotEntity {
    private Long id;
    private Long tenantId;
    private Integer snapshotType;
    private Integer healthScore;
    private Integer totalActiveNodes;
    private Integer freshNodes;
    private Integer staleNodes;
    private Integer conflictNodes;
    private Integer expiredNodes;
    private Integer quarantinedNodes;
    private Integer draftArtifactNodes;
    private Integer compilerDriftNodes;
    private Integer openHighIssues;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Integer getSnapshotType() { return snapshotType; }
    public void setSnapshotType(Integer snapshotType) { this.snapshotType = snapshotType; }
    public Integer getHealthScore() { return healthScore; }
    public void setHealthScore(Integer healthScore) { this.healthScore = healthScore; }
    public Integer getTotalActiveNodes() { return totalActiveNodes; }
    public void setTotalActiveNodes(Integer totalActiveNodes) { this.totalActiveNodes = totalActiveNodes; }
    public Integer getFreshNodes() { return freshNodes; }
    public void setFreshNodes(Integer freshNodes) { this.freshNodes = freshNodes; }
    public Integer getStaleNodes() { return staleNodes; }
    public void setStaleNodes(Integer staleNodes) { this.staleNodes = staleNodes; }
    public Integer getConflictNodes() { return conflictNodes; }
    public void setConflictNodes(Integer conflictNodes) { this.conflictNodes = conflictNodes; }
    public Integer getExpiredNodes() { return expiredNodes; }
    public void setExpiredNodes(Integer expiredNodes) { this.expiredNodes = expiredNodes; }
    public Integer getQuarantinedNodes() { return quarantinedNodes; }
    public void setQuarantinedNodes(Integer quarantinedNodes) { this.quarantinedNodes = quarantinedNodes; }
    public Integer getDraftArtifactNodes() { return draftArtifactNodes; }
    public void setDraftArtifactNodes(Integer draftArtifactNodes) { this.draftArtifactNodes = draftArtifactNodes; }
    public Integer getCompilerDriftNodes() { return compilerDriftNodes; }
    public void setCompilerDriftNodes(Integer compilerDriftNodes) { this.compilerDriftNodes = compilerDriftNodes; }
    public Integer getOpenHighIssues() { return openHighIssues; }
    public void setOpenHighIssues(Integer openHighIssues) { this.openHighIssues = openHighIssues; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

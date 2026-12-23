package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_node_usage_stat：异步访问热度统计表，用于识别僵尸草稿产物。 */
public class AssetNodeUsageStatEntity {
    private Long nodeId;
    private Long tenantId;
    private Long hitCountTotal;
    private Integer hitCount30d;
    private LocalDateTime lastAccessedAt;
    private LocalDateTime updatedAt;

    public Long getNodeId() { return nodeId; }
    public void setNodeId(Long nodeId) { this.nodeId = nodeId; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getHitCountTotal() { return hitCountTotal; }
    public void setHitCountTotal(Long hitCountTotal) { this.hitCountTotal = hitCountTotal; }
    public Integer getHitCount30d() { return hitCount30d; }
    public void setHitCount30d(Integer hitCount30d) { this.hitCount30d = hitCount30d; }
    public LocalDateTime getLastAccessedAt() { return lastAccessedAt; }
    public void setLastAccessedAt(LocalDateTime lastAccessedAt) { this.lastAccessedAt = lastAccessedAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}

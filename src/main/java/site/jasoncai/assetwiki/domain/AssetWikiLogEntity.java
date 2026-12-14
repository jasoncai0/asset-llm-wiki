package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_wiki_log：只追加的节点演进审计日志。 */
public class AssetWikiLogEntity {
    private Long id;
    private Long tenantId;
    private Long nodeId;
    private Integer actionType; // 1:INGEST_RAW 2:COMPILE_WIKI 3:COMMIT_ARTIFACT 4:LINT_ALERT 5:RESOLVE_ISSUE
    private String actor;
    private String summary;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getNodeId() { return nodeId; }
    public void setNodeId(Long nodeId) { this.nodeId = nodeId; }
    public Integer getActionType() { return actionType; }
    public void setActionType(Integer actionType) { this.actionType = actionType; }
    public String getActor() { return actor; }
    public void setActor(String actor) { this.actor = actor; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

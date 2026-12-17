package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/**
 * 对应 asset_wiki_link：资产之间的显式有向关系边。
 * 一条边由 source -> target 加 link_type 唯一确定；软删除由 deleted_at 标记，
 * 唯一键包含 deleted_at，因此同一对节点可以重建同类型边。
 */
public class AssetWikiLinkEntity {
    /** 关系边主键，自增。 */
    private Long id;
    /** 租户ID；所有边查询必须带租户隔离。 */
    private Long tenantId;
    /** 起点节点ID（asset_node.id）；有向边 source -> target。 */
    private Long sourceNodeId;
    /** 终点节点ID（asset_node.id）；应用层禁止 source=target。 */
    private Long targetNodeId;
    /**
     * 关系类型，取值见 {@link LinkType}：
     * 1=REFERENCES 引用，2=DERIVED_FROM 衍生自，3=CONTRADICTS 事实冲突，4=SUPERSEDES 版本替代。
     * 有向，同一对节点可并存多种类型，并参与唯一键。
     */
    private Integer linkType;
    /** 关系说明；编译器写冲突/替代原因，手动边可选，空值用类型中文名。 */
    private String relationNote;
    /** 软删除时间：0=有效，>0=删除时刻（epoch millis）；参与唯一键。 */
    private Long deletedAt;
    /** 创建者：compiler:&lt;provider&gt; 编译生成，user:&lt;principal&gt; 手动添加，system 系统初始化。 */
    private String createdBy;
    /** UTC 创建时间。 */
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getSourceNodeId() { return sourceNodeId; }
    public void setSourceNodeId(Long sourceNodeId) { this.sourceNodeId = sourceNodeId; }
    public Long getTargetNodeId() { return targetNodeId; }
    public void setTargetNodeId(Long targetNodeId) { this.targetNodeId = targetNodeId; }
    public Integer getLinkType() { return linkType; }
    public void setLinkType(Integer linkType) { this.linkType = linkType; }
    public String getRelationNote() { return relationNote; }
    public void setRelationNote(String relationNote) { this.relationNote = relationNote; }
    public Long getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Long deletedAt) { this.deletedAt = deletedAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

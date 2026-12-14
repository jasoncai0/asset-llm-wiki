package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_acl：按主体（用户/角色）对资源树前缀授予权限位掩码，主体类型 1=USER、2=ROLE。 */
public class AssetAclEntity {
    private Long id;
    private Long tenantId;
    private Integer subjectType; // 1:USER, 2:ROLE
    private String subjectId;
    private Long grantNodeId;
    private String grantPathPrefix;
    private Integer permMask;
    private Long deletedAt;
    private String createdBy;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Integer getSubjectType() { return subjectType; }
    public void setSubjectType(Integer subjectType) { this.subjectType = subjectType; }
    public String getSubjectId() { return subjectId; }
    public void setSubjectId(String subjectId) { this.subjectId = subjectId; }
    public Long getGrantNodeId() { return grantNodeId; }
    public void setGrantNodeId(Long grantNodeId) { this.grantNodeId = grantNodeId; }
    public String getGrantPathPrefix() { return grantPathPrefix; }
    public void setGrantPathPrefix(String grantPathPrefix) { this.grantPathPrefix = grantPathPrefix; }
    public Integer getPermMask() { return permMask; }
    public void setPermMask(Integer permMask) { this.permMask = permMask; }
    public Long getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Long deletedAt) { this.deletedAt = deletedAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

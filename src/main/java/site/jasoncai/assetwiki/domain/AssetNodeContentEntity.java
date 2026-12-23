package site.jasoncai.assetwiki.domain;

import java.time.LocalDateTime;

/** 对应 asset_node_content：与节点 1:1 的大文本分表，保存 L1 大纲和 L2 编译全文，避免撑大主表。 */
public class AssetNodeContentEntity {
    private Long nodeId;
    private Long tenantId;
    private String l1Outline;
    private String l2CompiledMd;
    private Integer schemaVersion;
    private String compilerProvider;
    private Long compiledRawId;
    private String compiledRawSha256;
    private String compilerModel;
    private Integer promptVersion;
    private Integer version;
    private String createdBy;
    private String updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getNodeId() { return nodeId; }
    public void setNodeId(Long nodeId) { this.nodeId = nodeId; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getL1Outline() { return l1Outline; }
    public void setL1Outline(String l1Outline) { this.l1Outline = l1Outline; }
    public String getL2CompiledMd() { return l2CompiledMd; }
    public void setL2CompiledMd(String l2CompiledMd) { this.l2CompiledMd = l2CompiledMd; }
    public Integer getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(Integer schemaVersion) { this.schemaVersion = schemaVersion; }
    public String getCompilerProvider() { return compilerProvider; }
    public void setCompilerProvider(String compilerProvider) { this.compilerProvider = compilerProvider; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Long getCompiledRawId() { return compiledRawId; }
    public void setCompiledRawId(Long compiledRawId) { this.compiledRawId = compiledRawId; }
    public String getCompiledRawSha256() { return compiledRawSha256; }
    public void setCompiledRawSha256(String compiledRawSha256) { this.compiledRawSha256 = compiledRawSha256; }
    public String getCompilerModel() { return compilerModel; }
    public void setCompilerModel(String compilerModel) { this.compilerModel = compilerModel; }
    public Integer getPromptVersion() { return promptVersion; }
    public void setPromptVersion(Integer promptVersion) { this.promptVersion = promptVersion; }
}

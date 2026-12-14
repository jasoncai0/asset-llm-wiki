package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLogEntity;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLogMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Wiki Health & Governance Engine (Karpathy Lint loop + Enterprise Asset Hygiene).
 * Detects:
 * 1. FACT_CONTRADICTION (compile-time parameter/spec clashes)
 * 2. UPSTREAM_STALE (downstream assets whose upstream spec changed)
 * 3. ORPHAN_ASSET (non-directory assets with zero incoming and zero outgoing wiki links)
 * 4. BROKEN_LINK (edges referencing missing or soft-deleted nodes)
 * Executes in O(1) constant batch SQL queries without N+1 loops.
 */
@Service
public class WikiLintService {

    private final AssetNodeMapper assetNodeMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final PermissionTreeGuard permissionTreeGuard;

    public WikiLintService(AssetNodeMapper assetNodeMapper,
                           AssetWikiLinkMapper assetWikiLinkMapper,
                           AssetLintIssueMapper assetLintIssueMapper,
                           AssetWikiLogMapper assetWikiLogMapper,
                           PermissionTreeGuard permissionTreeGuard) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.permissionTreeGuard = permissionTreeGuard;
    }

    @Transactional(rollbackFor = Exception.class)
    public WikiDtos.LintReportResponse runFullLintScan() {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
        if ((grantSnapshot.effectivePermMask("/") & PermBit.ADMIN_LINT) != PermBit.ADMIN_LINT) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要空间管理权限 (ADMIN_LINT) 才可执行全量健康巡检");
        }

        long tenantId = principal.tenantId();
        List<AssetNodeEntity> allNodes = assetNodeMapper.selectTenantCatalogKeyset(tenantId, 0L, 500);
        List<AssetWikiLinkEntity> allLinks = assetWikiLinkMapper.selectTenantLinksKeyset(tenantId, 0L, 1000);

        Map<Long, AssetNodeEntity> nodeMap = new HashMap<>(allNodes.size() * 2);
        for (AssetNodeEntity n : allNodes) {
            nodeMap.put(n.getId(), n);
        }

        Set<Long> connectedNodeIds = new HashSet<>();
        List<AssetLintIssueEntity> structuralIssues = new ArrayList<>();

        for (AssetWikiLinkEntity link : allLinks) {
            boolean srcExists = nodeMap.containsKey(link.getSourceNodeId());
            boolean dstExists = nodeMap.containsKey(link.getTargetNodeId());
            if (srcExists) {
                connectedNodeIds.add(link.getSourceNodeId());
            }
            if (dstExists) {
                connectedNodeIds.add(link.getTargetNodeId());
            }
            if (srcExists && !dstExists) {
                AssetLintIssueEntity broken = new AssetLintIssueEntity();
                broken.setTenantId(tenantId);
                broken.setPrimaryNodeId(link.getSourceNodeId());
                broken.setRelatedNodeId(link.getTargetNodeId());
                broken.setIssueType(LintIssueType.BROKEN_LINK.getCode());
                broken.setSeverity(2);
                broken.setDetailMsg("检测到失效引用断链：目标节点 ID=" + link.getTargetNodeId() + " 不存在或已归档");
                broken.setCreatedBy("lint:" + principal.userId());
                broken.setUpdatedBy("lint:" + principal.userId());
                structuralIssues.add(broken);
            }
        }

        for (AssetNodeEntity node : allNodes) {
            if (node.getAssetType() == AssetType.SPACE.getCode()) {
                continue;
            }
            if (!connectedNodeIds.contains(node.getId())) {
                AssetLintIssueEntity orphan = new AssetLintIssueEntity();
                orphan.setTenantId(tenantId);
                orphan.setPrimaryNodeId(node.getId());
                orphan.setRelatedNodeId(0L);
                orphan.setIssueType(LintIssueType.ORPHAN_ASSET.getCode());
                orphan.setSeverity(3);
                orphan.setDetailMsg("孤儿资产告警：《" + node.getTitle() + "》(" + node.getSlug() + ") 没有任何出边或反向引用边");
                orphan.setCreatedBy("lint:" + principal.userId());
                orphan.setUpdatedBy("lint:" + principal.userId());
                structuralIssues.add(orphan);
            }
        }

        assetLintIssueMapper.resolveOpenStructuralIssues(tenantId, "lint:" + principal.userId());
        for (List<AssetLintIssueEntity> chunk : BatchUtils.partition(structuralIssues, BatchUtils.DEFAULT_BATCH_SIZE)) {
            assetLintIssueMapper.batchInsertIssues(chunk);
        }

        AssetWikiLogEntity logEntity = new AssetWikiLogEntity();
        logEntity.setTenantId(tenantId);
        logEntity.setNodeId(0L);
        logEntity.setActionType(4);
        logEntity.setActor("lint:" + principal.userId());
        logEntity.setSummary("执行知识图谱健康巡检：扫描节点 " + allNodes.size() + " 个、关系边 " + allLinks.size()
                + " 条，刷新结构性问题 " + structuralIssues.size() + " 项");
        assetWikiLogMapper.insertLog(logEntity);

        return buildReport(tenantId, nodeMap, grantSnapshot);
    }

    public WikiDtos.LintReportResponse listOpenIssues() {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
        List<AssetNodeEntity> allNodes = assetNodeMapper.selectTenantCatalogKeyset(principal.tenantId(), 0L, 500);
        Map<Long, AssetNodeEntity> nodeMap = new HashMap<>(allNodes.size() * 2);
        for (AssetNodeEntity n : allNodes) {
            nodeMap.put(n.getId(), n);
        }
        return buildReport(principal.tenantId(), nodeMap, grantSnapshot);
    }

    @Transactional(rollbackFor = Exception.class)
    public void resolveIssue(long issueId) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
        if ((grantSnapshot.effectivePermMask("/") & PermBit.WRITE_INGEST) != PermBit.WRITE_INGEST) {
            throw new BizException(ErrorCode.FORBIDDEN, "无权消解健康巡检问题");
        }
        assetLintIssueMapper.resolveIssueById(principal.tenantId(), issueId, principal.userId());

        AssetWikiLogEntity logEntity = new AssetWikiLogEntity();
        logEntity.setTenantId(principal.tenantId());
        logEntity.setNodeId(0L);
        logEntity.setActionType(5);
        logEntity.setActor("user:" + principal.userId());
        logEntity.setSummary("人工确认消解 Lint 告警单 #" + issueId);
        assetWikiLogMapper.insertLog(logEntity);
    }

    private WikiDtos.LintReportResponse buildReport(long tenantId,
                                                    Map<Long, AssetNodeEntity> nodeMap,
                                                    PermissionTreeGuard.GrantSnapshot grantSnapshot) {
        List<AssetLintIssueEntity> rawIssues = assetLintIssueMapper.selectOpenIssuesKeyset(tenantId, 0L, 200);
        int contradictions = 0;
        int stales = 0;
        int orphans = 0;
        int broken = 0;
        List<WikiDtos.LintIssueView> views = new ArrayList<>();

        for (AssetLintIssueEntity issue : rawIssues) {
            AssetNodeEntity primary = nodeMap.get(issue.getPrimaryNodeId());
            if (primary != null && !grantSnapshot.canAccess(primary, PermBit.DISCOVER_L0_L1)) {
                continue;
            }
            AssetNodeEntity related = nodeMap.get(issue.getRelatedNodeId());
            LintIssueType type = LintIssueType.fromCode(issue.getIssueType());
            switch (type) {
                case FACT_CONTRADICTION -> contradictions++;
                case UPSTREAM_STALE -> stales++;
                case ORPHAN_ASSET -> orphans++;
                case BROKEN_LINK -> broken++;
            }
            views.add(new WikiDtos.LintIssueView(
                    issue.getId(),
                    issue.getPrimaryNodeId(),
                    primary != null ? primary.getSlug() : "deleted",
                    primary != null ? primary.getTitle() : "已归档节点",
                    issue.getRelatedNodeId(),
                    related != null ? related.getSlug() : "",
                    type.getNameCode(),
                    type.getLabel(),
                    issue.getSeverity(),
                    issue.getDetailMsg(),
                    issue.getCreatedAt()
            ));
        }

        return new WikiDtos.LintReportResponse(
                views.size(), contradictions, stales, orphans, broken, views
        );
    }
}

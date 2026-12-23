package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLogEntity;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLogMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Wiki 健康与治理引擎：统一委托 KnowledgeRotPatrolService 执行全量 Keyset 分页巡检，
 * 消除旧版 500 节点 / 1000 边截断盲区，保证 REST /lint/scan、/health/patrol 与 MCP wiki_run_lint 口径一致。
 */
@Service
public class WikiLintService {

    private final AssetNodeMapper assetNodeMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final PermissionTreeGuard permissionTreeGuard;
    private final KnowledgeRotPatrolService knowledgeRotPatrolService;

    public WikiLintService(AssetNodeMapper assetNodeMapper,
                           AssetLintIssueMapper assetLintIssueMapper,
                           AssetWikiLogMapper assetWikiLogMapper,
                           PermissionTreeGuard permissionTreeGuard,
                           KnowledgeRotPatrolService knowledgeRotPatrolService) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.permissionTreeGuard = permissionTreeGuard;
        this.knowledgeRotPatrolService = knowledgeRotPatrolService;
    }

    public WikiDtos.LintReportResponse runFullLintScan() {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
        if ((grantSnapshot.effectivePermMask("/") & PermBit.ADMIN_LINT) != PermBit.ADMIN_LINT) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要空间管理权限 (ADMIN_LINT) 才可执行全量健康巡检");
        }

        long tenantId = principal.tenantId();
        knowledgeRotPatrolService.patrolTenant(tenantId, false, 2, "lint:" + principal.userId());
        return buildReport(tenantId, grantSnapshot);
    }

    public WikiDtos.LintReportResponse listOpenIssues() {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
        return buildReport(principal.tenantId(), grantSnapshot);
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
                                                    PermissionTreeGuard.GrantSnapshot grantSnapshot) {
        List<AssetLintIssueEntity> rawIssues = assetLintIssueMapper.selectOpenIssuesKeyset(tenantId, 0L, 200);
        Set<Long> lookupIds = new LinkedHashSet<>();
        for (AssetLintIssueEntity issue : rawIssues) {
            if (issue.getPrimaryNodeId() != null && issue.getPrimaryNodeId() > 0) {
                lookupIds.add(issue.getPrimaryNodeId());
            }
            if (issue.getRelatedNodeId() != null && issue.getRelatedNodeId() > 0) {
                lookupIds.add(issue.getRelatedNodeId());
            }
        }
        Map<Long, AssetNodeEntity> nodeMap = new HashMap<>(lookupIds.size() * 2);
        if (!lookupIds.isEmpty()) {
            for (AssetNodeEntity n : assetNodeMapper.selectByIds(tenantId, new ArrayList<>(lookupIds))) {
                nodeMap.put(n.getId(), n);
            }
        }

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
                default -> {
                    // EXPIRED_ASSET / REVIEW_OVERDUE / COMPILER_DRIFT / ZOMBIE_ARTIFACT / STALE_DERIVATION 归入总计数
                }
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

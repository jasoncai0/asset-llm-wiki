package site.jasoncai.assetwiki.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetHealthSnapshotEntity;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;
import site.jasoncai.assetwiki.domain.AssetNodeContentEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetNodeUsageStatEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLogEntity;
import site.jasoncai.assetwiki.domain.AuthorityTier;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.FreshnessStatus;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.domain.OutboxEventEntity;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.AntiRotDtos;
import site.jasoncai.assetwiki.mapper.AssetHealthSnapshotMapper;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeContentMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeUsageStatMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLogMapper;
import site.jasoncai.assetwiki.mapper.OutboxEventMapper;
import site.jasoncai.assetwiki.mapper.PatrolLeaseMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 防线 5：全量 Keyset 分页防腐巡检、冲突 SLA 自动隔离、限速自愈与健康度快照服务。
 * 彻底消除旧版 500 节点 / 1000 边截断盲区；全程批量 SQL，不加载 MEDIUMTEXT L2 正文，事务内零远程调用。
 */
@Service
public class KnowledgeRotPatrolService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRotPatrolService.class);
    private static final String LEASE_KEY = "knowledge_rot_patrol";
    private static final List<Integer> PATROL_REFRESH_ISSUE_TYPES = List.of(
            LintIssueType.ORPHAN_ASSET.getCode(),
            LintIssueType.BROKEN_LINK.getCode(),
            LintIssueType.EXPIRED_ASSET.getCode(),
            LintIssueType.REVIEW_OVERDUE.getCode(),
            LintIssueType.COMPILER_DRIFT.getCode(),
            LintIssueType.ZOMBIE_ARTIFACT.getCode()
    );

    private final AssetNodeMapper assetNodeMapper;
    private final AssetNodeContentMapper assetNodeContentMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetNodeUsageStatMapper usageStatMapper;
    private final AssetHealthSnapshotMapper healthSnapshotMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final OutboxEventMapper outboxEventMapper;
    private final PatrolLeaseMapper patrolLeaseMapper;
    private final PermissionTreeGuard permissionTreeGuard;
    private final L0CatalogCache l0CatalogCache;
    private final TransactionTemplate txTemplate;

    private final String instanceId = "node-" + UUID.randomUUID().toString().substring(0, 8);
    private final boolean patrolEnabled;
    private final int pageSize;
    private final int leaseSeconds;
    private final int activePromptVersion;
    private final int conflictSlaDays;
    private final int zombieDraftDays;
    private final int autoHealCooldownMinutes;
    private final int autoHealMaxPerBatch;

    public KnowledgeRotPatrolService(AssetNodeMapper assetNodeMapper,
                                     AssetNodeContentMapper assetNodeContentMapper,
                                     AssetWikiLinkMapper assetWikiLinkMapper,
                                     AssetLintIssueMapper assetLintIssueMapper,
                                     AssetNodeUsageStatMapper usageStatMapper,
                                     AssetHealthSnapshotMapper healthSnapshotMapper,
                                     AssetWikiLogMapper assetWikiLogMapper,
                                     OutboxEventMapper outboxEventMapper,
                                     PatrolLeaseMapper patrolLeaseMapper,
                                     PermissionTreeGuard permissionTreeGuard,
                                     L0CatalogCache l0CatalogCache,
                                     TransactionTemplate txTemplate,
                                     @Value("${asset-wiki.anti-rot.patrol.enabled:true}") boolean patrolEnabled,
                                     @Value("${asset-wiki.anti-rot.patrol.page-size:500}") int pageSize,
                                     @Value("${asset-wiki.anti-rot.patrol.lease-seconds:300}") int leaseSeconds,
                                     @Value("${asset-wiki.anti-rot.active-prompt-version:1}") int activePromptVersion,
                                     @Value("${asset-wiki.anti-rot.conflict-quarantine-sla-days:7}") int conflictSlaDays,
                                     @Value("${asset-wiki.anti-rot.zombie-draft-days:30}") int zombieDraftDays,
                                     @Value("${asset-wiki.anti-rot.auto-heal.cooldown-minutes:30}") int autoHealCooldownMinutes,
                                     @Value("${asset-wiki.anti-rot.auto-heal.max-enqueue-per-minute:20}") int autoHealMaxPerBatch) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetNodeContentMapper = assetNodeContentMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.usageStatMapper = usageStatMapper;
        this.healthSnapshotMapper = healthSnapshotMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.outboxEventMapper = outboxEventMapper;
        this.patrolLeaseMapper = patrolLeaseMapper;
        this.permissionTreeGuard = permissionTreeGuard;
        this.l0CatalogCache = l0CatalogCache;
        this.txTemplate = txTemplate;
        this.patrolEnabled = patrolEnabled;
        this.pageSize = Math.max(50, Math.min(pageSize, 1000));
        this.leaseSeconds = Math.max(30, leaseSeconds);
        this.activePromptVersion = activePromptVersion;
        this.conflictSlaDays = Math.max(1, conflictSlaDays);
        this.zombieDraftDays = Math.max(1, zombieDraftDays);
        this.autoHealCooldownMinutes = Math.max(1, autoHealCooldownMinutes);
        this.autoHealMaxPerBatch = Math.max(1, autoHealMaxPerBatch);
    }

    @Scheduled(cron = "${asset-wiki.anti-rot.patrol.cron:0 */15 * * * *}")
    public void scheduledPatrol() {
        if (!patrolEnabled) {
            return;
        }
        List<Long> tenants = assetNodeMapper.selectDistinctTenantIds(500);
        for (Long tenantId : tenants) {
            String tenantLeaseKey = LEASE_KEY + ":tenant:" + tenantId;
            LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
            Boolean acquired = txTemplate.execute(status -> {
                patrolLeaseMapper.initLeaseIfAbsent(tenantLeaseKey, "", nowUtc.minusSeconds(1));
                return patrolLeaseMapper.tryAcquireLease(
                        tenantLeaseKey, instanceId, nowUtc, nowUtc.plusSeconds(leaseSeconds)) > 0;
            });
            if (!Boolean.TRUE.equals(acquired)) {
                continue;
            }
            try {
                patrolTenantInternal(tenantId, false, 1, "patrol:scheduled", tenantLeaseKey);
            } catch (Exception ex) {
                log.warn("Scheduled anti-rot patrol failed for tenantId={}: {}", tenantId, ex.getMessage());
            }
        }
    }

    public AntiRotDtos.PatrolRunResponse triggerManualPatrol(boolean dryRun) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);
        if ((grants.effectivePermMask("/") & PermBit.ADMIN_LINT) != PermBit.ADMIN_LINT) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要空间管理权限 (ADMIN_LINT) 才可执行防腐巡检");
        }
        return patrolTenant(principal.tenantId(), dryRun, 2, "patrol:" + principal.userId());
    }

    public AntiRotDtos.HealthOverviewResponse getHealthOverview() {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);
        if (grants.discoverPathPrefixes().isEmpty()) {
            throw new BizException(ErrorCode.FORBIDDEN, "当前账号无空间发现权限");
        }

        List<AssetHealthSnapshotEntity> recent = healthSnapshotMapper.selectRecentByTenant(tenantId, 14);
        if (recent.isEmpty()) {
            // 尚未跑过巡检时实时预演一份快照（不落状态变更）
            AntiRotDtos.PatrolRunResponse preview = patrolTenant(tenantId, true, 2, "overview-preview");
            AntiRotDtos.HealthSnapshotView liveView = new AntiRotDtos.HealthSnapshotView(
                    0L, "LIVE_PREVIEW", preview.healthScore(), preview.scannedNodes(),
                    Math.max(0, preview.scannedNodes() - preview.newlyExpiredCount() - preview.newlyQuarantinedCount()),
                    0, 0, preview.newlyExpiredCount(), preview.newlyQuarantinedCount(),
                    0, preview.compilerDriftCount(), 0, LocalDateTime.now(ZoneOffset.UTC)
            );
            return new AntiRotDtos.HealthOverviewResponse(tenantId, liveView, List.of());
        }
        List<AntiRotDtos.HealthSnapshotView> views = recent.stream().map(KnowledgeRotPatrolService::toSnapshotView).toList();
        return new AntiRotDtos.HealthOverviewResponse(tenantId, views.get(0), views);
    }

    /**
     * 管理员手动/按配额触发对租户内 STALE / COMPILER_DRIFT 节点的限速自愈重编入队。
     */
    public AntiRotDtos.AutoHealResponse triggerAutoHeal() {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);
        if ((grants.effectivePermMask("/") & PermBit.ADMIN_LINT) != PermBit.ADMIN_LINT) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要空间管理权限 (ADMIN_LINT) 才可触发自动自愈");
        }

        List<AssetNodeEntity> allNodes = scanAllTenantNodesKeyset(tenantId);
        Map<Long, AssetNodeContentEntity> contentMap = loadContentMetaBatch(tenantId, allNodes);
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime cooldownCutoff = nowUtc.minusMinutes(autoHealCooldownMinutes);

        List<AssetNodeEntity> eligible = new ArrayList<>();
        for (AssetNodeEntity node : allNodes) {
            if (node.getAssetType() == AssetType.SPACE.getCode()) {
                continue;
            }
            if (node.getLatestRawId() == null || node.getLatestRawId() <= 0) {
                continue;
            }
            int cs = node.getCompileStatus() != null ? node.getCompileStatus() : CompileStatus.ACTIVE_VERIFIED.getCode();
            int fs = node.getFreshnessStatus() != null ? node.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
            if (cs == CompileStatus.CONFLICT_DETECTED.getCode()
                    || fs == FreshnessStatus.SUPERSEDED.getCode()
                    || fs == FreshnessStatus.QUARANTINED.getCode()) {
                continue;
            }
            if (node.getLastAutoRecompiledAt() != null && node.getLastAutoRecompiledAt().isAfter(cooldownCutoff)) {
                continue;
            }
            AssetNodeContentEntity content = contentMap.get(node.getId());
            boolean isStale = cs == CompileStatus.STALE.getCode();
            boolean isDrift = isCompilerDrifted(node, content);
            if (isStale || isDrift) {
                eligible.add(node);
            }
        }

        List<Long> enqueuedIds = new ArrayList<>();
        if (!eligible.isEmpty()) {
            txTemplate.executeWithoutResult(status -> {
                for (AssetNodeEntity candidate : eligible) {
                    if (enqueuedIds.size() >= autoHealMaxPerBatch) {
                        break;
                    }
                    OutboxEventEntity outbox = new OutboxEventEntity();
                    outbox.setTenantId(tenantId);
                    outbox.setEventType(StalePropagationService.EVENT_RECOMPILE_STALE);
                    outbox.setAggregateId(candidate.getId());
                    outbox.setPayloadRefId(candidate.getLatestRawId());
                    outbox.setPreferredProvider("");
                    outboxEventMapper.insertEvent(outbox);
                    enqueuedIds.add(candidate.getId());
                }
                if (!enqueuedIds.isEmpty()) {
                    assetNodeMapper.batchUpdateAutoRecompiledAt(
                            tenantId, enqueuedIds, nowUtc, "auto-heal:" + principal.userId());
                }
            });
        }
        return new AntiRotDtos.AutoHealResponse(tenantId, eligible.size(), enqueuedIds.size(), enqueuedIds);
    }

    public AntiRotDtos.PatrolRunResponse patrolTenant(long tenantId, boolean dryRun, int snapshotType, String actor) {
        return patrolTenantInternal(tenantId, dryRun, snapshotType, actor, null);
    }

    private void renewLeaseIfNeeded(String leaseKey) {
        if (leaseKey == null || leaseKey.isBlank()) {
            return;
        }
        LocalDateTime extended = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(leaseSeconds);
        patrolLeaseMapper.renewLease(leaseKey, instanceId, extended);
    }

    private AntiRotDtos.PatrolRunResponse patrolTenantInternal(long tenantId,
                                                               boolean dryRun,
                                                               int snapshotType,
                                                               String actor,
                                                               String leaseKey) {
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);

        // Pass 1：流式扫全量有效节点 ID 集合（仅存 Long ID，不留实体列表，防大租户 OOM）
        Set<Long> activeNodeIds = new HashSet<>();
        int scannedNodesCount = 0;
        long nodeCursor = 0L;
        while (true) {
            List<AssetNodeEntity> page = assetNodeMapper.selectTenantCatalogKeyset(tenantId, nodeCursor, pageSize);
            if (page.isEmpty()) {
                break;
            }
            for (AssetNodeEntity n : page) {
                activeNodeIds.add(n.getId());
            }
            scannedNodesCount += page.size();
            nodeCursor = page.get(page.size() - 1).getId();
            if (page.size() < pageSize) {
                break;
            }
            renewLeaseIfNeeded(leaseKey);
        }

        // Pass 2：流式扫开放工单统计高危数与冲突 SLA 超期节点
        Set<Long> conflictSlaBreachedNodeIds = new HashSet<>();
        int openHighIssues = 0;
        long issueCursor = 0L;
        while (true) {
            List<AssetLintIssueEntity> page = assetLintIssueMapper.selectOpenIssuesKeyset(tenantId, issueCursor, pageSize);
            if (page.isEmpty()) {
                break;
            }
            for (AssetLintIssueEntity iss : page) {
                if (iss.getSeverity() != null && iss.getSeverity() == 1) {
                    openHighIssues++;
                }
                if (iss.getIssueType() == LintIssueType.FACT_CONTRADICTION.getCode()) {
                    boolean breached = (iss.getSlaDeadlineAt() != null && iss.getSlaDeadlineAt().isBefore(nowUtc))
                            || (iss.getSlaDeadlineAt() == null && iss.getCreatedAt() != null
                            && iss.getCreatedAt().plusDays(conflictSlaDays).isBefore(nowUtc));
                    if (breached) {
                        conflictSlaBreachedNodeIds.add(iss.getPrimaryNodeId());
                    }
                }
            }
            issueCursor = page.get(page.size() - 1).getId();
            if (page.size() < pageSize) {
                break;
            }
        }

        // Pass 3：流式扫关系边（仅构建 connectedNodeIds 与断链工单，不滞留全量边对象）
        Set<Long> connectedNodeIds = new HashSet<>();
        List<AssetLintIssueEntity> newIssues = new ArrayList<>();
        int scannedLinksCount = 0;
        int brokenCount = 0;
        long linkCursor = 0L;
        int linkPageSize = Math.min(1000, pageSize * 2);
        while (true) {
            List<AssetWikiLinkEntity> page = assetWikiLinkMapper.selectTenantLinksKeyset(tenantId, linkCursor, linkPageSize);
            if (page.isEmpty()) {
                break;
            }
            scannedLinksCount += page.size();
            for (AssetWikiLinkEntity link : page) {
                boolean srcExists = activeNodeIds.contains(link.getSourceNodeId());
                boolean dstExists = activeNodeIds.contains(link.getTargetNodeId());
                if (srcExists) {
                    connectedNodeIds.add(link.getSourceNodeId());
                }
                if (dstExists) {
                    connectedNodeIds.add(link.getTargetNodeId());
                }
                if (srcExists && !dstExists) {
                    brokenCount++;
                    newIssues.add(buildIssue(tenantId, link.getSourceNodeId(), link.getTargetNodeId(),
                            LintIssueType.BROKEN_LINK, 2,
                            "检测到失效引用断链：目标节点 ID=" + link.getTargetNodeId() + " 不存在或已归档", actor));
                }
            }
            linkCursor = page.get(page.size() - 1).getId();
            if (page.size() < linkPageSize) {
                break;
            }
            renewLeaseIfNeeded(leaseKey);
        }

        List<Long> newlyExpiredIds = new ArrayList<>();
        List<Long> newlyDueReviewIds = new ArrayList<>();
        List<Long> newlyQuarantinedIds = new ArrayList<>();

        int totalActiveNonSpace = 0;
        int freshCount = 0;
        int staleCount = 0;
        int conflictCount = 0;
        int expiredCount = 0;
        int quarantinedCount = 0;
        int draftCount = 0;
        int driftCount = 0;
        int zombieCount = 0;
        int orphanCount = 0;
        int compilableCount = 0;
        int syncedCount = 0;
        int authoritativeCount = 0;

        LocalDateTime zombieCutoff = nowUtc.minusDays(zombieDraftDays);
        LocalDateTime conflictCutoff = nowUtc.minusDays(conflictSlaDays);

        // Pass 4：按页流式处理节点，每页只批量加载轻量元数据（零 l1_outline/l2_compiled_md），处理完即释放页内存
        nodeCursor = 0L;
        while (true) {
            List<AssetNodeEntity> page = assetNodeMapper.selectTenantCatalogKeyset(tenantId, nodeCursor, pageSize);
            if (page.isEmpty()) {
                break;
            }
            Map<Long, AssetNodeContentEntity> contentMap = loadContentMetaBatch(tenantId, page);
            Map<Long, AssetNodeUsageStatEntity> usageMap = loadUsageStatBatch(tenantId, page);

            for (AssetNodeEntity node : page) {
                if (node.getAssetType() == AssetType.SPACE.getCode()) {
                    continue;
                }
                totalActiveNonSpace++;
                int cs = node.getCompileStatus() != null ? node.getCompileStatus() : CompileStatus.ACTIVE_VERIFIED.getCode();
                int fs = node.getFreshnessStatus() != null ? node.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
                int tier = node.getAuthorityTier() != null ? node.getAuthorityTier() : AuthorityTier.VERIFIED_DERIVED.getCode();

                if (tier <= AuthorityTier.VERIFIED_DERIVED.getCode()) {
                    authoritativeCount++;
                } else if (tier == AuthorityTier.DRAFT_ARTIFACT.getCode()) {
                    draftCount++;
                }

                if (cs == CompileStatus.STALE.getCode()) {
                    staleCount++;
                } else if (cs == CompileStatus.CONFLICT_DETECTED.getCode()) {
                    conflictCount++;
                }

                // 1. 冲突超 SLA 自动隔离
                int effectiveFs = fs;
                boolean conflictOverdue = cs == CompileStatus.CONFLICT_DETECTED.getCode()
                        && (conflictSlaBreachedNodeIds.contains(node.getId())
                        || (node.getUpdatedAt() != null && node.getUpdatedAt().isBefore(conflictCutoff)));
                if (conflictOverdue && fs != FreshnessStatus.QUARANTINED.getCode() && fs != FreshnessStatus.SUPERSEDED.getCode()) {
                    newlyQuarantinedIds.add(node.getId());
                    effectiveFs = FreshnessStatus.QUARANTINED.getCode();
                }

                // 2. 有效期到期检查
                if (node.getValidUntil() != null && node.getValidUntil().isBefore(nowUtc)
                        && effectiveFs != FreshnessStatus.SUPERSEDED.getCode()
                        && effectiveFs != FreshnessStatus.QUARANTINED.getCode()) {
                    if (effectiveFs != FreshnessStatus.EXPIRED.getCode()) {
                        newlyExpiredIds.add(node.getId());
                        effectiveFs = FreshnessStatus.EXPIRED.getCode();
                    }
                    newIssues.add(buildIssue(tenantId, node.getId(), 0L, LintIssueType.EXPIRED_ASSET, 1,
                            "资产《" + node.getTitle() + "》已过有效期 valid_until=" + node.getValidUntil(), actor));
                } else if (node.getNextReviewAt() != null && node.getNextReviewAt().isBefore(nowUtc)
                        && effectiveFs == FreshnessStatus.FRESH.getCode()) {
                    // 3. 定期复核到期检查
                    newlyDueReviewIds.add(node.getId());
                    effectiveFs = FreshnessStatus.DUE_FOR_REVIEW.getCode();
                    newIssues.add(buildIssue(tenantId, node.getId(), 0L, LintIssueType.REVIEW_OVERDUE, 2,
                            "资产《" + node.getTitle() + "》已超定期复核点 next_review_at=" + node.getNextReviewAt(), actor));
                }

                if (effectiveFs == FreshnessStatus.FRESH.getCode()) {
                    freshCount++;
                } else if (effectiveFs == FreshnessStatus.EXPIRED.getCode()) {
                    expiredCount++;
                } else if (effectiveFs == FreshnessStatus.QUARANTINED.getCode()) {
                    quarantinedCount++;
                }

                // 4. 编译漂移检查
                if (node.getLatestRawId() != null && node.getLatestRawId() > 0
                        && effectiveFs != FreshnessStatus.SUPERSEDED.getCode()) {
                    compilableCount++;
                    AssetNodeContentEntity content = contentMap.get(node.getId());
                    if (isCompilerDrifted(node, content)) {
                        driftCount++;
                        newIssues.add(buildIssue(tenantId, node.getId(), 0L, LintIssueType.COMPILER_DRIFT, 2,
                                "资产《" + node.getTitle() + "》编译产物与最新原文或编译器版本脱节，建议重编", actor));
                    } else {
                        syncedCount++;
                    }
                }

                // 5. 僵尸草稿检查
                if (tier == AuthorityTier.DRAFT_ARTIFACT.getCode()
                        && node.getCreatedAt() != null && node.getCreatedAt().isBefore(zombieCutoff)) {
                    AssetNodeUsageStatEntity stat = usageMap.get(node.getId());
                    boolean neverOrOldAccess = stat == null
                            || stat.getLastAccessedAt() == null
                            || stat.getLastAccessedAt().isBefore(zombieCutoff);
                    if (neverOrOldAccess) {
                        zombieCount++;
                        newIssues.add(buildIssue(tenantId, node.getId(), 0L, LintIssueType.ZOMBIE_ARTIFACT, 3,
                                "隔离草稿《" + node.getTitle() + "》超过 " + zombieDraftDays + " 天无访问且未晋升，建议归档清理", actor));
                    }
                }

                // 6. 孤儿资产检查
                if (!connectedNodeIds.contains(node.getId())) {
                    orphanCount++;
                    newIssues.add(buildIssue(tenantId, node.getId(), 0L, LintIssueType.ORPHAN_ASSET, 3,
                            "孤儿资产告警：《" + node.getTitle() + "》(" + node.getSlug() + ") 没有任何出边或反向引用边", actor));
                }
            }
            nodeCursor = page.get(page.size() - 1).getId();
            if (page.size() < pageSize) {
                break;
            }
            renewLeaseIfNeeded(leaseKey);
        }

        double freshnessRate = totalActiveNonSpace == 0 ? 1.0 : (double) freshCount / totalActiveNonSpace;
        double authorityRate = totalActiveNonSpace == 0 ? 1.0 : (double) authoritativeCount / totalActiveNonSpace;
        double compilerSyncRate = compilableCount == 0 ? 1.0 : (double) syncedCount / compilableCount;
        double issuePenaltyFactor = totalActiveNonSpace == 0
                ? 1.0
                : Math.max(0.0, 1.0 - ((double) openHighIssues / totalActiveNonSpace));
        int healthScore = (int) Math.max(0, Math.min(100, Math.round(
                40.0 * freshnessRate + 25.0 * authorityRate + 20.0 * compilerSyncRate + 15.0 * issuePenaltyFactor)));

        if (!dryRun) {
            final int finalFresh = freshCount;
            final int finalStale = staleCount;
            final int finalConflict = conflictCount;
            final int finalExpired = expiredCount;
            final int finalQuarantined = quarantinedCount;
            final int finalDraft = draftCount;
            final int finalDrift = driftCount;
            final int finalOpenHigh = openHighIssues;
            final int finalTotal = totalActiveNonSpace;
            final int finalScannedNodes = scannedNodesCount;

            txTemplate.executeWithoutResult(status -> {
                if (!newlyExpiredIds.isEmpty()) {
                    for (List<Long> chunk : BatchUtils.partition(newlyExpiredIds, BatchUtils.DEFAULT_BATCH_SIZE)) {
                        assetNodeMapper.batchUpdateFreshnessStatus(tenantId, chunk, FreshnessStatus.EXPIRED.getCode(), actor);
                    }
                }
                if (!newlyDueReviewIds.isEmpty()) {
                    for (List<Long> chunk : BatchUtils.partition(newlyDueReviewIds, BatchUtils.DEFAULT_BATCH_SIZE)) {
                        assetNodeMapper.batchUpdateFreshnessStatus(tenantId, chunk, FreshnessStatus.DUE_FOR_REVIEW.getCode(), actor);
                    }
                }
                if (!newlyQuarantinedIds.isEmpty()) {
                    for (List<Long> chunk : BatchUtils.partition(newlyQuarantinedIds, BatchUtils.DEFAULT_BATCH_SIZE)) {
                        assetNodeMapper.batchUpdateFreshnessStatus(tenantId, chunk, FreshnessStatus.QUARANTINED.getCode(), actor);
                    }
                }

                assetLintIssueMapper.resolveOpenByTypes(tenantId, PATROL_REFRESH_ISSUE_TYPES, actor);
                for (List<AssetLintIssueEntity> chunk : BatchUtils.partition(newIssues, BatchUtils.DEFAULT_BATCH_SIZE)) {
                    assetLintIssueMapper.batchInsertIssues(chunk);
                }

                AssetHealthSnapshotEntity snapshot = new AssetHealthSnapshotEntity();
                snapshot.setTenantId(tenantId);
                snapshot.setSnapshotType(snapshotType);
                snapshot.setHealthScore(healthScore);
                snapshot.setTotalActiveNodes(finalTotal);
                snapshot.setFreshNodes(finalFresh);
                snapshot.setStaleNodes(finalStale);
                snapshot.setConflictNodes(finalConflict);
                snapshot.setExpiredNodes(finalExpired);
                snapshot.setQuarantinedNodes(finalQuarantined);
                snapshot.setDraftArtifactNodes(finalDraft);
                snapshot.setCompilerDriftNodes(finalDrift);
                snapshot.setOpenHighIssues(finalOpenHigh);
                healthSnapshotMapper.insertSnapshot(snapshot);

                AssetWikiLogEntity logEntity = new AssetWikiLogEntity();
                logEntity.setTenantId(tenantId);
                logEntity.setNodeId(0L);
                logEntity.setActionType(4);
                logEntity.setActor(actor);
                logEntity.setSummary("防腐全量分页巡检完成：扫描节点 " + finalScannedNodes + "、过期 " + newlyExpiredIds.size()
                        + "、超期复核 " + newlyDueReviewIds.size() + "、SLA 隔离 " + newlyQuarantinedIds.size()
                        + "、编译漂移 " + finalDrift + "，健康分 " + healthScore);
                assetWikiLogMapper.insertLog(logEntity);

                l0CatalogCache.invalidateTenantAfterCommit(tenantId);
            });
        }

        return new AntiRotDtos.PatrolRunResponse(
                tenantId, dryRun, scannedNodesCount, scannedLinksCount,
                newlyExpiredIds.size(), newlyDueReviewIds.size(), newlyQuarantinedIds.size(),
                driftCount, zombieCount, orphanCount, brokenCount, healthScore
        );
    }

    private boolean isCompilerDrifted(AssetNodeEntity node, AssetNodeContentEntity content) {
        if (content == null) {
            return true;
        }
        long compiledRawId = content.getCompiledRawId() != null ? content.getCompiledRawId() : 0L;
        int promptVer = content.getPromptVersion() != null ? content.getPromptVersion() : 1;
        // 兼容 V5 迁移前的历史数据（compiledRawId==0 时仅看 promptVersion）
        if (compiledRawId > 0 && !node.getLatestRawId().equals(compiledRawId)) {
            return true;
        }
        return promptVer < activePromptVersion;
    }

    private List<AssetNodeEntity> scanAllTenantNodesKeyset(long tenantId) {
        List<AssetNodeEntity> result = new ArrayList<>();
        long cursor = 0L;
        while (true) {
            List<AssetNodeEntity> page = assetNodeMapper.selectTenantCatalogKeyset(tenantId, cursor, pageSize);
            if (page.isEmpty()) {
                break;
            }
            result.addAll(page);
            cursor = page.get(page.size() - 1).getId();
            if (page.size() < pageSize) {
                break;
            }
        }
        return result;
    }

    private List<AssetWikiLinkEntity> scanAllTenantLinksKeyset(long tenantId) {
        List<AssetWikiLinkEntity> result = new ArrayList<>();
        long cursor = 0L;
        int linkPageSize = Math.min(1000, pageSize * 2);
        while (true) {
            List<AssetWikiLinkEntity> page = assetWikiLinkMapper.selectTenantLinksKeyset(tenantId, cursor, linkPageSize);
            if (page.isEmpty()) {
                break;
            }
            result.addAll(page);
            cursor = page.get(page.size() - 1).getId();
            if (page.size() < linkPageSize) {
                break;
            }
        }
        return result;
    }

    private List<AssetLintIssueEntity> scanAllOpenIssuesKeyset(long tenantId) {
        List<AssetLintIssueEntity> result = new ArrayList<>();
        long cursor = 0L;
        while (true) {
            List<AssetLintIssueEntity> page = assetLintIssueMapper.selectOpenIssuesKeyset(tenantId, cursor, pageSize);
            if (page.isEmpty()) {
                break;
            }
            result.addAll(page);
            cursor = page.get(page.size() - 1).getId();
            if (page.size() < pageSize) {
                break;
            }
        }
        return result;
    }

    private Map<Long, AssetNodeContentEntity> loadContentMetaBatch(long tenantId, List<AssetNodeEntity> nodes) {
        Map<Long, AssetNodeContentEntity> map = new HashMap<>();
        List<Long> ids = nodes.stream()
                .filter(n -> n.getAssetType() != AssetType.SPACE.getCode())
                .map(AssetNodeEntity::getId)
                .toList();
        for (List<Long> chunk : BatchUtils.partition(ids, BatchUtils.DEFAULT_BATCH_SIZE)) {
            for (AssetNodeContentEntity c : assetNodeContentMapper.selectContentMetaByNodeIds(tenantId, chunk)) {
                map.put(c.getNodeId(), c);
            }
        }
        return map;
    }

    private Map<Long, AssetNodeUsageStatEntity> loadUsageStatBatch(long tenantId, List<AssetNodeEntity> nodes) {
        Map<Long, AssetNodeUsageStatEntity> map = new HashMap<>();
        List<Long> ids = nodes.stream()
                .filter(n -> n.getAssetType() != AssetType.SPACE.getCode())
                .map(AssetNodeEntity::getId)
                .toList();
        for (List<Long> chunk : BatchUtils.partition(ids, BatchUtils.DEFAULT_BATCH_SIZE)) {
            for (AssetNodeUsageStatEntity s : usageStatMapper.selectByNodeIds(tenantId, chunk)) {
                map.put(s.getNodeId(), s);
            }
        }
        return map;
    }

    private static AssetLintIssueEntity buildIssue(long tenantId, long primaryId, long relatedId,
                                                   LintIssueType type, int severity, String detail, String actor) {
        AssetLintIssueEntity issue = new AssetLintIssueEntity();
        issue.setTenantId(tenantId);
        issue.setPrimaryNodeId(primaryId);
        issue.setRelatedNodeId(relatedId);
        issue.setRootCauseNodeId(primaryId);
        issue.setPropagationHop(0);
        issue.setIssueType(type.getCode());
        issue.setSeverity(severity);
        issue.setDetailMsg(detail.length() > 500 ? detail.substring(0, 500) : detail);
        issue.setCreatedBy(actor);
        issue.setUpdatedBy(actor);
        return issue;
    }

    private static AntiRotDtos.HealthSnapshotView toSnapshotView(AssetHealthSnapshotEntity e) {
        return new AntiRotDtos.HealthSnapshotView(
                e.getId(),
                e.getSnapshotType() != null && e.getSnapshotType() == 1 ? "SCHEDULED_PATROL" : "MANUAL_LINT",
                e.getHealthScore() != null ? e.getHealthScore() : 100,
                e.getTotalActiveNodes() != null ? e.getTotalActiveNodes() : 0,
                e.getFreshNodes() != null ? e.getFreshNodes() : 0,
                e.getStaleNodes() != null ? e.getStaleNodes() : 0,
                e.getConflictNodes() != null ? e.getConflictNodes() : 0,
                e.getExpiredNodes() != null ? e.getExpiredNodes() : 0,
                e.getQuarantinedNodes() != null ? e.getQuarantinedNodes() : 0,
                e.getDraftArtifactNodes() != null ? e.getDraftArtifactNodes() : 0,
                e.getCompilerDriftNodes() != null ? e.getCompilerDriftNodes() : 0,
                e.getOpenHighIssues() != null ? e.getOpenHighIssues() : 0,
                e.getCreatedAt()
        );
    }
}

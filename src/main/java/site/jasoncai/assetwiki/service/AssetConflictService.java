package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;
import site.jasoncai.assetwiki.domain.AssetNodeContentEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetRawSourceEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLogEntity;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.LinkType;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeContentMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetRawSourceMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLogMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 资产解冲突服务：
 * 不仅关闭 Lint 问题单，还联动推进节点编译状态机、转换 CONTRADICTS 冲突边（如转为 SUPERSEDES 或 REFERENCES）、
 * 按需迁移/恢复受波及的下游 STALE 资产，并支持在线修订原文后重走事务外 Outbox 编译。
 * 红线遵守：所有短事务由 TransactionTemplate 显式包裹，事务内零远程调用，批量 SQL 零 N+1。
 */
@Service
public class AssetConflictService {

    private final AssetNodeMapper assetNodeMapper;
    private final AssetNodeContentMapper assetNodeContentMapper;
    private final AssetRawSourceMapper assetRawSourceMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final PermissionTreeGuard permissionTreeGuard;
    private final L0CatalogCache l0CatalogCache;
    private final OutboxCompileService outboxCompileService;
    private final TransactionTemplate txTemplate;

    public AssetConflictService(AssetNodeMapper assetNodeMapper,
                                AssetNodeContentMapper assetNodeContentMapper,
                                AssetRawSourceMapper assetRawSourceMapper,
                                AssetWikiLinkMapper assetWikiLinkMapper,
                                AssetLintIssueMapper assetLintIssueMapper,
                                AssetWikiLogMapper assetWikiLogMapper,
                                PermissionTreeGuard permissionTreeGuard,
                                L0CatalogCache l0CatalogCache,
                                OutboxCompileService outboxCompileService,
                                TransactionTemplate txTemplate) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetNodeContentMapper = assetNodeContentMapper;
        this.assetRawSourceMapper = assetRawSourceMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.permissionTreeGuard = permissionTreeGuard;
        this.l0CatalogCache = l0CatalogCache;
        this.outboxCompileService = outboxCompileService;
        this.txTemplate = txTemplate;
    }

    /**
     * 读取指定节点的冲突上下文（对端冲突规范对比、CONTRADICTS 边、未消解工单及受波及的下游 STALE 资产）。
     * 全程固定条数批量查询，零循环单条 SQL。
     */
    public WikiDtos.ConflictContextResponse getConflictContext(long nodeId) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);

        AssetNodeEntity current = assetNodeMapper.selectById(tenantId, nodeId);
        grants.requireAccess(current, PermBit.DISCOVER_L0_L1);

        List<AssetWikiLinkEntity> nodeLinks = assetWikiLinkMapper.selectBidirectionalByNodeIds(
                tenantId, List.of(nodeId), 100);
        List<AssetLintIssueEntity> allOpenIssues = assetLintIssueMapper.selectOpenIssuesKeyset(
                tenantId, 0L, 200);

        Set<Long> conflictPeerIds = new LinkedHashSet<>();
        List<WikiDtos.EdgeView> contradictEdges = new ArrayList<>();
        for (AssetWikiLinkEntity l : nodeLinks) {
            if (l.getLinkType() == LinkType.CONTRADICTS.getCode()) {
                long peerId = l.getSourceNodeId().equals(nodeId) ? l.getTargetNodeId() : l.getSourceNodeId();
                conflictPeerIds.add(peerId);
                LinkType lt = LinkType.fromCode(l.getLinkType());
                contradictEdges.add(new WikiDtos.EdgeView(
                        l.getId(), l.getSourceNodeId(), l.getTargetNodeId(),
                        lt.getNameCode(), lt.getLabel(), l.getRelationNote(), l.getCreatedBy()
                ));
            }
        }

        Set<Long> downstreamIds = new LinkedHashSet<>();
        Map<Long, String> downstreamReasons = new HashMap<>();
        List<AssetLintIssueEntity> relevantIssues = new ArrayList<>();

        for (AssetLintIssueEntity iss : allOpenIssues) {
            boolean touchesCurrent = iss.getPrimaryNodeId().equals(nodeId)
                    || (iss.getRelatedNodeId() != null && iss.getRelatedNodeId().equals(nodeId));
            if (!touchesCurrent) {
                continue;
            }
            relevantIssues.add(iss);
            if (iss.getIssueType() == LintIssueType.FACT_CONTRADICTION.getCode()) {
                if (iss.getPrimaryNodeId().equals(nodeId) && iss.getRelatedNodeId() != null && iss.getRelatedNodeId() > 0) {
                    conflictPeerIds.add(iss.getRelatedNodeId());
                } else if (!iss.getPrimaryNodeId().equals(nodeId)) {
                    conflictPeerIds.add(iss.getPrimaryNodeId());
                }
            } else if (iss.getIssueType() == LintIssueType.UPSTREAM_STALE.getCode()
                    && iss.getRelatedNodeId() != null
                    && iss.getRelatedNodeId().equals(nodeId)) {
                downstreamIds.add(iss.getPrimaryNodeId());
                downstreamReasons.put(iss.getPrimaryNodeId(), iss.getDetailMsg());
            }
        }

        // 同时查冲突对端节点的反向引用者，补齐所有受该冲突波及的 STALE 下游资产
        if (!conflictPeerIds.isEmpty()) {
            List<AssetWikiLinkEntity> peerLinks = assetWikiLinkMapper.selectBidirectionalByNodeIds(
                    tenantId, new ArrayList<>(conflictPeerIds), 200);
            for (AssetWikiLinkEntity pl : peerLinks) {
                if (conflictPeerIds.contains(pl.getTargetNodeId())
                        && !pl.getSourceNodeId().equals(nodeId)
                        && !conflictPeerIds.contains(pl.getSourceNodeId())) {
                    downstreamIds.add(pl.getSourceNodeId());
                    downstreamReasons.putIfAbsent(pl.getSourceNodeId(), "引用了处于冲突争议中的旧版规范");
                }
            }
        }

        Set<Long> batchLookupIds = new LinkedHashSet<>();
        batchLookupIds.add(nodeId);
        batchLookupIds.addAll(conflictPeerIds);
        batchLookupIds.addAll(downstreamIds);

        Map<Long, AssetNodeEntity> nodeMap = new HashMap<>();
        for (AssetNodeEntity n : assetNodeMapper.selectByIds(tenantId, new ArrayList<>(batchLookupIds))) {
            if (grants.canAccess(n, PermBit.DISCOVER_L0_L1)) {
                nodeMap.put(n.getId(), n);
            }
        }
        nodeMap.put(nodeId, current);

        Map<Long, String> l1Map = new HashMap<>();
        List<Long> l1TargetIds = new ArrayList<>(nodeMap.keySet());
        if (!l1TargetIds.isEmpty()) {
            for (AssetNodeContentEntity c : assetNodeContentMapper.selectL1OutlineByNodeIds(tenantId, l1TargetIds)) {
                l1Map.put(c.getNodeId(), c.getL1Outline());
            }
        }

        WikiDtos.ConflictPeerCard currentCard = toPeerCard(current, l1Map.getOrDefault(nodeId, current.getL0Summary()));

        List<WikiDtos.ConflictPeerCard> peerCards = new ArrayList<>();
        for (Long pid : conflictPeerIds) {
            AssetNodeEntity peer = nodeMap.get(pid);
            if (peer != null) {
                peerCards.add(toPeerCard(peer, l1Map.getOrDefault(pid, peer.getL0Summary())));
            }
        }

        List<WikiDtos.CascadedNodeTrace> impactedDownstream = new ArrayList<>();
        for (Long did : downstreamIds) {
            AssetNodeEntity dn = nodeMap.get(did);
            if (dn != null) {
                impactedDownstream.add(new WikiDtos.CascadedNodeTrace(
                        dn.getId(),
                        dn.getSlug(),
                        dn.getTitle(),
                        CompileStatus.fromCode(dn.getCompileStatus()).getNameCode(),
                        downstreamReasons.getOrDefault(did, "")
                ));
            }
        }

        List<WikiDtos.LintIssueView> issueViews = new ArrayList<>();
        for (AssetLintIssueEntity iss : relevantIssues) {
            AssetNodeEntity pNode = nodeMap.get(iss.getPrimaryNodeId());
            AssetNodeEntity rNode = nodeMap.get(iss.getRelatedNodeId());
            LintIssueType lt = LintIssueType.fromCode(iss.getIssueType());
            issueViews.add(new WikiDtos.LintIssueView(
                    iss.getId(),
                    iss.getPrimaryNodeId(),
                    pNode != null ? pNode.getSlug() : "node-" + iss.getPrimaryNodeId(),
                    pNode != null ? pNode.getTitle() : "#" + iss.getPrimaryNodeId(),
                    iss.getRelatedNodeId() != null ? iss.getRelatedNodeId() : 0L,
                    rNode != null ? rNode.getSlug() : "",
                    lt.getNameCode(),
                    lt.getLabel(),
                    iss.getSeverity(),
                    iss.getDetailMsg(),
                    iss.getCreatedAt()
            ));
        }

        String rawText = "";
        if (grants.canAccess(current, PermBit.READ_L2_RAW)
                && current.getLatestRawId() != null
                && current.getLatestRawId() > 0) {
            AssetRawSourceEntity raw = assetRawSourceMapper.selectById(tenantId, current.getLatestRawId());
            if (raw != null) {
                rawText = raw.getRawText();
            }
        }

        return new WikiDtos.ConflictContextResponse(
                currentCard,
                peerCards,
                contradictEdges,
                issueViews,
                impactedDownstream,
                rawText
        );
    }

    /**
     * 执行资产解冲突策略：
     * - SUPERSEDE_PEER：采纳当前节点并建立 SUPERSEDES 替代旧规范（可选将下游引用平滑迁移至当前新版并恢复 ACTIVE_VERIFIED）
     * - KEEP_PEER_ARCHIVE_CURRENT：保留存量旧规范，软删除归档当前冲突节点，并清理其冲突边与下游陈旧标记
     * - COEXIST_EXEMPT：特批双版本并存，将 CONTRADICTS 冲突边转为 REFERENCES 说明边并置为 ACTIVE_VERIFIED
     * - EDIT_RAW_AND_RECOMPILE：在线修订原文，在数据库事务外重新走 Outbox 编译；若冲突已消除则自动恢复受波及下游
     */
    public WikiDtos.ResolveConflictResponse resolveConflict(long nodeId, WikiDtos.ResolveConflictRequest req) {
        String strategy = req.strategy().trim().toUpperCase();
        if ("EDIT_RAW_AND_RECOMPILE".equals(strategy)) {
            return resolveByEditRawAndRecompile(nodeId, req);
        }
        WikiDtos.ResolveConflictResponse txResult = txTemplate.execute(status ->
                executeInShortTx(nodeId, strategy, req));
        if (txResult == null) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "解冲突事务未返回结果");
        }
        return txResult;
    }

    private WikiDtos.ResolveConflictResponse resolveByEditRawAndRecompile(long nodeId,
                                                                          WikiDtos.ResolveConflictRequest req) {
        if (req.updatedRawText() == null || req.updatedRawText().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "EDIT_RAW_AND_RECOMPILE 策略必须提供修订后的 updatedRawText");
        }
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);
        AssetNodeEntity current = assetNodeMapper.selectById(tenantId, nodeId);
        grants.requireAccess(current, PermBit.WRITE_INGEST);

        if (req.expectedVersion() != null && !req.expectedVersion().equals(current.getVersion())) {
            throw new BizException(ErrorCode.CONFLICT_VERSION, "节点版本已变化，请刷新冲突面板后重试");
        }

        // 在事务外调用现有的幂等入库 + Outbox 编译流水线
        WikiDtos.IngestAssetResponse ingested = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        current.getParentId(),
                        current.getSlug(),
                        current.getTitle(),
                        current.getAssetType(),
                        current.getSlug() + "-resolved-v" + (current.getVersion() + 1) + ".md",
                        req.updatedRawText(),
                        "resolve-edit-" + nodeId + "-" + System.currentTimeMillis(),
                        "",
                        true
                )
        );

        // 若修订后重编译不再有冲突（转为 ACTIVE_VERIFIED），在短事务内恢复此前因它置为 STALE 的下游资产
        return txTemplate.execute(status -> {
            AssetNodeEntity refreshed = assetNodeMapper.selectById(tenantId, nodeId);
            String newStatus = refreshed != null
                    ? CompileStatus.fromCode(refreshed.getCompileStatus()).getNameCode()
                    : ingested.compileStatus();
            List<WikiDtos.CascadedNodeTrace> healed = new ArrayList<>();
            int closedIssues = 0;

            if (refreshed != null && refreshed.getCompileStatus() == CompileStatus.ACTIVE_VERIFIED.getCode()
                    && req.healDownstreamStale()) {
                List<AssetLintIssueEntity> openIssues = assetLintIssueMapper.selectOpenIssuesKeyset(tenantId, 0L, 200);
                List<Long> staleIssueIds = new ArrayList<>();
                Set<Long> downstreamNodeIds = new LinkedHashSet<>();
                for (AssetLintIssueEntity iss : openIssues) {
                    if (iss.getIssueType() == LintIssueType.UPSTREAM_STALE.getCode()
                            && iss.getRelatedNodeId() != null
                            && iss.getRelatedNodeId().equals(nodeId)) {
                        staleIssueIds.add(iss.getId());
                        downstreamNodeIds.add(iss.getPrimaryNodeId());
                    }
                }
                if (!staleIssueIds.isEmpty()) {
                    closedIssues += assetLintIssueMapper.batchResolveByIds(tenantId, staleIssueIds, principal.userId());
                }
                if (!downstreamNodeIds.isEmpty()) {
                    List<Long> idList = new ArrayList<>(downstreamNodeIds);
                    assetNodeMapper.batchRestoreStaleToVerified(tenantId, idList, principal.userId());
                    for (AssetNodeEntity dn : assetNodeMapper.selectByIds(tenantId, idList)) {
                        healed.add(new WikiDtos.CascadedNodeTrace(
                                dn.getId(), dn.getSlug(), dn.getTitle(),
                                CompileStatus.fromCode(dn.getCompileStatus()).getNameCode(),
                                "上游冲突已通过修订原文消除，恢复已验证状态"
                        ));
                    }
                }
            }

            appendConflictLog(tenantId, nodeId, principal.userId(),
                    "解冲突 [修订原文并重编]《" + current.getTitle() + "》-> 状态 " + newStatus
                            + "，恢复下游资产 " + healed.size() + " 个");
            l0CatalogCache.invalidateTenantAfterCommit(tenantId);

            return new WikiDtos.ResolveConflictResponse(
                    "EDIT_RAW_AND_RECOMPILE",
                    nodeId,
                    current.getSlug(),
                    newStatus,
                    null,
                    "",
                    "",
                    "重新执行 Outbox 编译刷新出边，当前状态=" + newStatus,
                    closedIssues,
                    healed
            );
        });
    }

    private WikiDtos.ResolveConflictResponse executeInShortTx(long nodeId,
                                                              String strategy,
                                                              WikiDtos.ResolveConflictRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);

        AssetNodeEntity current = assetNodeMapper.selectById(tenantId, nodeId);
        grants.requireAccess(current, PermBit.WRITE_INGEST);

        int expectedVer = req.expectedVersion() != null ? req.expectedVersion() : current.getVersion();
        long nowMs = System.currentTimeMillis();
        String note = (req.resolutionNote() == null || req.resolutionNote().isBlank())
                ? "人工确认解冲突"
                : req.resolutionNote().trim();

        // 1. 批量读取该节点的双向边与租户未消解工单
        List<AssetWikiLinkEntity> nodeLinks = assetWikiLinkMapper.selectBidirectionalByNodeIds(
                tenantId, List.of(nodeId), 200);
        List<AssetLintIssueEntity> openIssues = assetLintIssueMapper.selectOpenIssuesKeyset(tenantId, 0L, 200);

        // 定位冲突对端节点 ID
        Long resolvedPeerId = (req.peerNodeId() != null && req.peerNodeId() > 0) ? req.peerNodeId() : null;
        List<Long> contradictEdgeIds = new ArrayList<>();
        List<Long> allNodeEdgeIds = new ArrayList<>();

        for (AssetWikiLinkEntity l : nodeLinks) {
            allNodeEdgeIds.add(l.getId());
            if (l.getLinkType() == LinkType.CONTRADICTS.getCode()) {
                long candidatePeer = l.getSourceNodeId().equals(nodeId) ? l.getTargetNodeId() : l.getSourceNodeId();
                if (resolvedPeerId == null) {
                    resolvedPeerId = candidatePeer;
                }
                if (resolvedPeerId.equals(candidatePeer)) {
                    contradictEdgeIds.add(l.getId());
                }
            }
        }

        if (resolvedPeerId == null) {
            for (AssetLintIssueEntity iss : openIssues) {
                if (iss.getIssueType() == LintIssueType.FACT_CONTRADICTION.getCode()
                        && iss.getPrimaryNodeId().equals(nodeId)
                        && iss.getRelatedNodeId() != null
                        && iss.getRelatedNodeId() > 0) {
                    resolvedPeerId = iss.getRelatedNodeId();
                    break;
                }
            }
        }

        AssetNodeEntity peerNode = (resolvedPeerId != null && resolvedPeerId > 0)
                ? assetNodeMapper.selectById(tenantId, resolvedPeerId)
                : null;
        if (peerNode != null) {
            grants.requireAccess(peerNode, PermBit.DISCOVER_L0_L1);
        }

        // 收集需关闭的 FACT_CONTRADICTION 工单与关联的 UPSTREAM_STALE 工单
        List<Long> issueIdsToClose = new ArrayList<>();
        Set<Long> downstreamNodeIdsToHeal = new LinkedHashSet<>();
        for (AssetLintIssueEntity iss : openIssues) {
            boolean isNodeContradiction = iss.getIssueType() == LintIssueType.FACT_CONTRADICTION.getCode()
                    && (iss.getPrimaryNodeId().equals(nodeId)
                    || (resolvedPeerId != null && iss.getPrimaryNodeId().equals(resolvedPeerId)
                    && Long.valueOf(nodeId).equals(iss.getRelatedNodeId())));
            if (isNodeContradiction) {
                issueIdsToClose.add(iss.getId());
            }
            boolean isDownstreamStaleFromConflict = iss.getIssueType() == LintIssueType.UPSTREAM_STALE.getCode()
                    && iss.getRelatedNodeId() != null
                    && iss.getRelatedNodeId().equals(nodeId);
            if (isDownstreamStaleFromConflict && (req.healDownstreamStale() || "KEEP_PEER_ARCHIVE_CURRENT".equals(strategy))) {
                issueIdsToClose.add(iss.getId());
                downstreamNodeIdsToHeal.add(iss.getPrimaryNodeId());
            }
        }

        List<WikiDtos.CascadedNodeTrace> healedTraces = new ArrayList<>();

        return switch (strategy) {
            case "SUPERSEDE_PEER" -> {
                int updated = assetNodeMapper.updateStatusWithVersion(
                        tenantId, nodeId, CompileStatus.ACTIVE_VERIFIED.getCode(), principal.userId(), expectedVer);
                if (updated == 0) {
                    throw new BizException(ErrorCode.CONFLICT_VERSION);
                }

                if (!contradictEdgeIds.isEmpty()) {
                    assetWikiLinkMapper.softDeleteByIds(tenantId, contradictEdgeIds, nowMs);
                }

                String edgeSummary = "已清除 CONTRADICTS 冲突边";
                if (peerNode != null) {
                    AssetWikiLinkEntity supersedesLink = new AssetWikiLinkEntity();
                    supersedesLink.setTenantId(tenantId);
                    supersedesLink.setSourceNodeId(nodeId);
                    supersedesLink.setTargetNodeId(peerNode.getId());
                    supersedesLink.setLinkType(LinkType.SUPERSEDES.getCode());
                    supersedesLink.setRelationNote("解冲突采纳新版替代旧规范：" + note);
                    supersedesLink.setCreatedBy("user:" + principal.userId());
                    assetWikiLinkMapper.insertIgnoreLink(supersedesLink);
                    // 防线 1 联动：将已被替代的旧规范标为 SUPERSEDED + SUPERSEDED_ARCHIVE 并记录替代目标 ID
                    assetNodeMapper.markSupersededBy(tenantId, peerNode.getId(), nodeId, principal.userId());
                    edgeSummary = current.getSlug() + " --[SUPERSEDES 版本替代]--> " + peerNode.getSlug();

                    // 若勾选同步迁移并恢复下游陈旧节点，批量将下游对旧规范的引用迁移到当前新版
                    if (req.healDownstreamStale()) {
                        List<AssetWikiLinkEntity> peerIncoming = assetWikiLinkMapper.selectIncomingByTargetId(
                                tenantId, peerNode.getId(), 200);
                        List<Long> oldRefEdgeIds = new ArrayList<>();
                        List<AssetWikiLinkEntity> migratedLinks = new ArrayList<>();
                        for (AssetWikiLinkEntity inc : peerIncoming) {
                            if (inc.getSourceNodeId().equals(nodeId)) {
                                continue;
                            }
                            if (inc.getLinkType() == LinkType.REFERENCES.getCode()) {
                                downstreamNodeIdsToHeal.add(inc.getSourceNodeId());
                                oldRefEdgeIds.add(inc.getId());
                                AssetWikiLinkEntity mig = new AssetWikiLinkEntity();
                                mig.setTenantId(tenantId);
                                mig.setSourceNodeId(inc.getSourceNodeId());
                                mig.setTargetNodeId(nodeId);
                                mig.setLinkType(LinkType.REFERENCES.getCode());
                                mig.setRelationNote("解冲突自动迁移至新版规范 " + current.getSlug());
                                mig.setCreatedBy("user:" + principal.userId());
                                migratedLinks.add(mig);
                            }
                        }
                        if (!oldRefEdgeIds.isEmpty()) {
                            assetWikiLinkMapper.softDeleteByIds(tenantId, oldRefEdgeIds, nowMs);
                        }
                        for (List<AssetWikiLinkEntity> chunk : BatchUtils.partition(migratedLinks, BatchUtils.DEFAULT_BATCH_SIZE)) {
                            assetWikiLinkMapper.batchInsertLinks(chunk);
                        }
                    }
                }

                int resolvedCount = issueIdsToClose.isEmpty()
                        ? 0
                        : assetLintIssueMapper.batchResolveByIds(tenantId, issueIdsToClose, principal.userId());
                healedTraces.addAll(restoreDownstreamBatch(tenantId, downstreamNodeIdsToHeal, principal.userId(),
                        "引用已迁移至新版《" + current.getTitle() + "》，解除 STALE"));

                appendConflictLog(tenantId, nodeId, principal.userId(),
                        "解冲突 [采纳新版替代旧规范]：" + edgeSummary + "，关闭工单 " + resolvedCount
                                + " 项，恢复下游资产 " + healedTraces.size() + " 个");
                l0CatalogCache.invalidateTenantAfterCommit(tenantId);

                yield new WikiDtos.ResolveConflictResponse(
                        strategy,
                        nodeId,
                        current.getSlug(),
                        CompileStatus.ACTIVE_VERIFIED.getNameCode(),
                        peerNode != null ? peerNode.getId() : null,
                        peerNode != null ? peerNode.getSlug() : "",
                        peerNode != null ? "SUPERSEDED_BY_NEW" : "",
                        edgeSummary,
                        resolvedCount,
                        healedTraces
                );
            }

            case "KEEP_PEER_ARCHIVE_CURRENT" -> {
                int deleted = assetNodeMapper.softDeleteNodeWithVersion(
                        tenantId, nodeId, nowMs, principal.userId(), expectedVer);
                if (deleted == 0) {
                    throw new BizException(ErrorCode.CONFLICT_VERSION);
                }
                if (!allNodeEdgeIds.isEmpty()) {
                    assetWikiLinkMapper.softDeleteByIds(tenantId, allNodeEdgeIds, nowMs);
                }
                int resolvedCount = issueIdsToClose.isEmpty()
                        ? 0
                        : assetLintIssueMapper.batchResolveByIds(tenantId, issueIdsToClose, principal.userId());
                healedTraces.addAll(restoreDownstreamBatch(tenantId, downstreamNodeIdsToHeal, principal.userId(),
                        "冲突资产已驳回归档，既有规范继续有效，解除 STALE"));

                appendConflictLog(tenantId, nodeId, principal.userId(),
                        "解冲突 [保留旧规范并归档冲突节点]：已归档《" + current.getTitle() + "》(" + current.getSlug()
                                + ")，清理关联边 " + allNodeEdgeIds.size() + " 条，恢复下游 " + healedTraces.size() + " 个");
                l0CatalogCache.invalidateTenantAfterCommit(tenantId);

                yield new WikiDtos.ResolveConflictResponse(
                        strategy,
                        nodeId,
                        current.getSlug(),
                        "ARCHIVED",
                        peerNode != null ? peerNode.getId() : null,
                        peerNode != null ? peerNode.getSlug() : "",
                        peerNode != null ? CompileStatus.fromCode(peerNode.getCompileStatus()).getNameCode() : "",
                        "软删归档冲突节点并清理 " + allNodeEdgeIds.size() + " 条关联边（零悬挂断链）",
                        resolvedCount,
                        healedTraces
                );
            }

            case "COEXIST_EXEMPT" -> {
                int updated = assetNodeMapper.updateStatusWithVersion(
                        tenantId, nodeId, CompileStatus.ACTIVE_VERIFIED.getCode(), principal.userId(), expectedVer);
                if (updated == 0) {
                    throw new BizException(ErrorCode.CONFLICT_VERSION);
                }
                if (!contradictEdgeIds.isEmpty()) {
                    assetWikiLinkMapper.softDeleteByIds(tenantId, contradictEdgeIds, nowMs);
                }
                String edgeSummary = "已移除 CONTRADICTS 冲突标记";
                if (peerNode != null) {
                    AssetWikiLinkEntity refLink = new AssetWikiLinkEntity();
                    refLink.setTenantId(tenantId);
                    refLink.setSourceNodeId(nodeId);
                    refLink.setTargetNodeId(peerNode.getId());
                    refLink.setLinkType(LinkType.REFERENCES.getCode());
                    refLink.setRelationNote("双版本并存豁免：" + note);
                    refLink.setCreatedBy("user:" + principal.userId());
                    assetWikiLinkMapper.insertIgnoreLink(refLink);
                    edgeSummary = current.getSlug() + " --[REFERENCES 并存豁免]--> " + peerNode.getSlug();
                }

                int resolvedCount = issueIdsToClose.isEmpty()
                        ? 0
                        : assetLintIssueMapper.batchResolveByIds(tenantId, issueIdsToClose, principal.userId());
                if (req.healDownstreamStale()) {
                    healedTraces.addAll(restoreDownstreamBatch(tenantId, downstreamNodeIdsToHeal, principal.userId(),
                            "双版本已豁免并存，恢复下游已验证状态"));
                }

                appendConflictLog(tenantId, nodeId, principal.userId(),
                        "解冲突 [双版本豁免并存]：" + edgeSummary + "，备注：" + note);
                l0CatalogCache.invalidateTenantAfterCommit(tenantId);

                yield new WikiDtos.ResolveConflictResponse(
                        strategy,
                        nodeId,
                        current.getSlug(),
                        CompileStatus.ACTIVE_VERIFIED.getNameCode(),
                        peerNode != null ? peerNode.getId() : null,
                        peerNode != null ? peerNode.getSlug() : "",
                        peerNode != null ? CompileStatus.fromCode(peerNode.getCompileStatus()).getNameCode() : "",
                        edgeSummary,
                        resolvedCount,
                        healedTraces
                );
            }

            default -> throw new BizException(ErrorCode.BAD_REQUEST, "未知解冲突策略: " + strategy);
        };
    }

    private List<WikiDtos.CascadedNodeTrace> restoreDownstreamBatch(long tenantId,
                                                                    Set<Long> downstreamIds,
                                                                    String updatedBy,
                                                                    String reason) {
        if (downstreamIds == null || downstreamIds.isEmpty()) {
            return List.of();
        }
        List<Long> idList = new ArrayList<>(downstreamIds);
        for (List<Long> chunk : BatchUtils.partition(idList, BatchUtils.DEFAULT_BATCH_SIZE)) {
            assetNodeMapper.batchRestoreStaleToVerified(tenantId, chunk, updatedBy);
        }
        List<WikiDtos.CascadedNodeTrace> traces = new ArrayList<>();
        for (AssetNodeEntity dn : assetNodeMapper.selectByIds(tenantId, idList)) {
            traces.add(new WikiDtos.CascadedNodeTrace(
                    dn.getId(),
                    dn.getSlug(),
                    dn.getTitle(),
                    CompileStatus.fromCode(dn.getCompileStatus()).getNameCode(),
                    reason
            ));
        }
        return traces;
    }

    private void appendConflictLog(long tenantId, long nodeId, String userId, String summary) {
        AssetWikiLogEntity logEntity = new AssetWikiLogEntity();
        logEntity.setTenantId(tenantId);
        logEntity.setNodeId(nodeId);
        logEntity.setActionType(7);
        logEntity.setActor("user:" + userId);
        logEntity.setSummary(summary.length() > 500 ? summary.substring(0, 500) : summary);
        assetWikiLogMapper.insertLog(logEntity);
    }

    private static WikiDtos.ConflictPeerCard toPeerCard(AssetNodeEntity n, String l1Outline) {
        return new WikiDtos.ConflictPeerCard(
                n.getId(),
                n.getSlug(),
                n.getTitle(),
                AssetType.fromCode(n.getAssetType()).getNameCode(),
                CompileStatus.fromCode(n.getCompileStatus()).getNameCode(),
                n.getVersion() != null ? n.getVersion() : 1,
                n.getPrimaryColorHex() != null ? n.getPrimaryColorHex() : "",
                n.getL0Summary(),
                l1Outline != null ? l1Outline : ""
        );
    }
}

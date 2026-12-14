package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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
import site.jasoncai.assetwiki.domain.IdempotencyRecordEntity;
import site.jasoncai.assetwiki.domain.LinkType;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.domain.OutboxEventEntity;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.WikiLlmModels;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeContentMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetRawSourceMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLogMapper;
import site.jasoncai.assetwiki.mapper.IdempotencyRecordMapper;
import site.jasoncai.assetwiki.mapper.OutboxEventMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure Local DB Transaction Service.
 * REDLINE ENFORCEMENT (backend-standards.md Section 2):
 * Every @Transactional method in this class executes ONLY local MySQL SQL statements.
 * ZERO HTTP / LLM / RPC / File IO calls are permitted inside any transaction here.
 * Cache invalidation is strictly deferred to TransactionSynchronization.afterCommit.
 */
@Service
public class AssetIngestTxService {

    private final AssetNodeMapper assetNodeMapper;
    private final AssetNodeContentMapper assetNodeContentMapper;
    private final AssetRawSourceMapper assetRawSourceMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final OutboxEventMapper outboxEventMapper;
    private final IdempotencyRecordMapper idempotencyRecordMapper;
    private final PermissionTreeGuard permissionTreeGuard;
    private final L0CatalogCache l0CatalogCache;

    public AssetIngestTxService(AssetNodeMapper assetNodeMapper,
                                AssetNodeContentMapper assetNodeContentMapper,
                                AssetRawSourceMapper assetRawSourceMapper,
                                AssetWikiLinkMapper assetWikiLinkMapper,
                                AssetLintIssueMapper assetLintIssueMapper,
                                AssetWikiLogMapper assetWikiLogMapper,
                                OutboxEventMapper outboxEventMapper,
                                IdempotencyRecordMapper idempotencyRecordMapper,
                                PermissionTreeGuard permissionTreeGuard,
                                L0CatalogCache l0CatalogCache) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetNodeContentMapper = assetNodeContentMapper;
        this.assetRawSourceMapper = assetRawSourceMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.outboxEventMapper = outboxEventMapper;
        this.idempotencyRecordMapper = idempotencyRecordMapper;
        this.permissionTreeGuard = permissionTreeGuard;
        this.l0CatalogCache = l0CatalogCache;
    }

    @Transactional(rollbackFor = Exception.class)
    public WikiDtos.IngestAssetResponse ingestRawAssetTx(WikiDtos.IngestAssetRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();

        // 1. Idempotency check
        AssetRawSourceEntity existingRaw = assetRawSourceMapper.selectByIdempotencyKey(tenantId, req.idempotencyKey());
        if (existingRaw != null) {
            AssetNodeEntity existingNode = assetNodeMapper.selectById(tenantId, existingRaw.getTargetNodeId());
            String status = existingNode != null
                    ? CompileStatus.fromCode(existingNode.getCompileStatus()).getNameCode()
                    : CompileStatus.PENDING_COMPILE.getNameCode();
            return new WikiDtos.IngestAssetResponse(
                    existingRaw.getTargetNodeId(),
                    existingRaw.getId(),
                    0L,
                    existingNode != null ? existingNode.getSlug() : req.slug(),
                    status,
                    true
            );
        }

        // 2. Server-side permission check on parent directory / space
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
        String parentPath = "/";
        int parentDepth = -1;
        if (req.parentId() > 0) {
            AssetNodeEntity parentNode = assetNodeMapper.selectById(tenantId, req.parentId());
            grantSnapshot.requireAccess(parentNode, PermBit.WRITE_INGEST);
            parentPath = parentNode.getMaterializedPath();
            parentDepth = parentNode.getDepth();
        } else {
            int rootMask = grantSnapshot.effectivePermMask("/");
            if ((rootMask & PermBit.WRITE_INGEST) != PermBit.WRITE_INGEST) {
                throw new BizException(ErrorCode.FORBIDDEN, "无权在租户根目录创建资产");
            }
        }

        // 3. Create or optimistic-lock update target asset_node
        AssetNodeEntity targetNode = assetNodeMapper.selectBySlug(tenantId, req.slug());
        boolean isNewNode = (targetNode == null);
        if (isNewNode) {
            targetNode = new AssetNodeEntity();
            targetNode.setTenantId(tenantId);
            targetNode.setParentId(req.parentId());
            targetNode.setMaterializedPath(parentPath);
            targetNode.setDepth(parentDepth + 1);
            targetNode.setAssetType(req.assetType());
            targetNode.setCompileStatus(CompileStatus.PENDING_COMPILE.getCode());
            targetNode.setSlug(req.slug());
            targetNode.setTitle(req.title());
            targetNode.setL0Summary("待编译原始资产：" + req.sourceName());
            targetNode.setPrimaryColorHex("");
            targetNode.setLatestRawId(0L);
            targetNode.setTokenEstimateL0(BatchUtils.estimateTokens(req.title() + " " + req.slug()));
            targetNode.setTokenEstimateL1(0);
            targetNode.setTokenEstimateL2(BatchUtils.estimateTokens(req.rawText()));
            targetNode.setCreatedBy(principal.userId());
            targetNode.setUpdatedBy(principal.userId());
            assetNodeMapper.insertNode(targetNode);

            String finalPath = parentPath + targetNode.getId() + "/";
            targetNode.setMaterializedPath(finalPath);
            assetNodeMapper.updateMaterializedPath(tenantId, targetNode.getId(), finalPath);
        } else {
            grantSnapshot.requireAccess(targetNode, PermBit.WRITE_INGEST);
        }

        // 4. Insert immutable raw source
        AssetRawSourceEntity rawEntity = new AssetRawSourceEntity();
        rawEntity.setTenantId(tenantId);
        rawEntity.setTargetNodeId(targetNode.getId());
        rawEntity.setIdempotencyKey(req.idempotencyKey());
        rawEntity.setSourceName(req.sourceName());
        rawEntity.setMimeType("text/markdown");
        rawEntity.setContentSha256(sha256Hex(req.rawText()));
        rawEntity.setRawText(req.rawText());
        rawEntity.setCreatedBy(principal.userId());
        assetRawSourceMapper.insertRaw(rawEntity);

        int expectedVer = isNewNode ? 1 : targetNode.getVersion();
        int updated = assetNodeMapper.markPendingCompileWithVersion(
                tenantId, targetNode.getId(), rawEntity.getId(), principal.userId(), expectedVer);
        if (updated == 0) {
            throw new BizException(ErrorCode.CONFLICT_VERSION);
        }

        // 5. Enqueue Outbox event for asynchronous LLM compilation
        OutboxEventEntity outbox = new OutboxEventEntity();
        outbox.setTenantId(tenantId);
        outbox.setEventType("COMPILE_ASSET");
        outbox.setAggregateId(targetNode.getId());
        outbox.setPayloadRefId(rawEntity.getId());
        outbox.setPreferredProvider(req.preferredProvider() != null ? req.preferredProvider().trim() : "");
        outboxEventMapper.insertEvent(outbox);

        // 6. Append chronological evolution log (log.md equivalent)
        appendLog(tenantId, targetNode.getId(), 1, "user:" + principal.userId(),
                "入库原始资产《" + req.title() + "》(source=" + req.sourceName() + ")，已投递 Outbox 编译队列");

        // 7. Cache-Aside: invalidate L0 cache AFTER transaction commit
        l0CatalogCache.invalidateTenantAfterCommit(tenantId);

        return new WikiDtos.IngestAssetResponse(
                targetNode.getId(),
                rawEntity.getId(),
                outbox.getId(),
                targetNode.getSlug(),
                CompileStatus.PENDING_COMPILE.getNameCode(),
                false
        );
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean tryClaimOutboxTx(long outboxId, int expectedVersion) {
        return outboxEventMapper.claimWithVersion(outboxId, expectedVersion) > 0;
    }

    @Transactional(rollbackFor = Exception.class)
    public void applyCompiledResultTx(long outboxId,
                                      AssetNodeEntity snapshotNode,
                                      WikiLlmModels.WikiCompileResult result,
                                      List<AssetNodeEntity> tenantCatalogPeers) {
        long tenantId = snapshotNode.getTenantId();
        long nodeId = snapshotNode.getId();

        Map<String, AssetNodeEntity> slugToPeer = new HashMap<>(tenantCatalogPeers.size() * 2);
        for (AssetNodeEntity peer : tenantCatalogPeers) {
            slugToPeer.put(peer.getSlug(), peer);
        }

        boolean hasContradiction = !result.contradictionNotes().isEmpty();
        List<AssetWikiLinkEntity> linksToInsert = new ArrayList<>();
        Set<Long> conflictedOrSupersededTargetIds = new LinkedHashSet<>();
        List<AssetLintIssueEntity> lintIssues = new ArrayList<>();

        for (WikiLlmModels.CompiledEdgeDraft draft : result.edges()) {
            AssetNodeEntity targetPeer = slugToPeer.get(draft.targetSlug());
            if (targetPeer == null || targetPeer.getId().equals(nodeId)) {
                continue;
            }
            LinkType linkType = parseLinkType(draft.linkType());
            if (linkType == LinkType.CONTRADICTS) {
                hasContradiction = true;
                conflictedOrSupersededTargetIds.add(targetPeer.getId());
            } else if (linkType == LinkType.SUPERSEDES) {
                conflictedOrSupersededTargetIds.add(targetPeer.getId());
            }

            AssetWikiLinkEntity link = new AssetWikiLinkEntity();
            link.setTenantId(tenantId);
            link.setSourceNodeId(nodeId);
            link.setTargetNodeId(targetPeer.getId());
            link.setLinkType(linkType.getCode());
            link.setRelationNote(draft.relationNote());
            link.setCreatedBy("compiler:" + result.providerUsed());
            linksToInsert.add(link);
        }

        CompileStatus finalStatus = hasContradiction
                ? CompileStatus.CONFLICT_DETECTED
                : CompileStatus.ACTIVE_VERIFIED;

        int tokenL0 = BatchUtils.estimateTokens(snapshotNode.getTitle() + " " + result.l0Summary());
        int tokenL1 = BatchUtils.estimateTokens(result.l1Outline());
        int tokenL2 = BatchUtils.estimateTokens(result.l2CompiledMd());

        // 1. Optimistic-lock update on asset_node
        int updated = assetNodeMapper.updateCompiledWithVersion(
                tenantId,
                nodeId,
                finalStatus.getCode(),
                result.l0Summary(),
                result.primaryColorHex() != null ? result.primaryColorHex() : "",
                tokenL0,
                tokenL1,
                tokenL2,
                "compiler:" + result.providerUsed(),
                snapshotNode.getVersion()
        );
        if (updated == 0) {
            throw new BizException(ErrorCode.CONFLICT_VERSION, "Concurrent update detected while applying Wiki compile result");
        }

        // 2. Upsert separated large text table asset_node_content
        AssetNodeContentEntity content = new AssetNodeContentEntity();
        content.setNodeId(nodeId);
        content.setTenantId(tenantId);
        content.setL1Outline(result.l1Outline());
        content.setL2CompiledMd(result.l2CompiledMd());
        content.setSchemaVersion(1);
        content.setCompilerProvider(result.providerUsed());
        content.setCreatedBy("compiler:" + result.providerUsed());
        content.setUpdatedBy("compiler:" + result.providerUsed());
        assetNodeContentMapper.upsertContent(content);

        // 3. Replace outgoing edges in batch (zero loop single-row inserts)
        assetWikiLinkMapper.softDeleteOutgoingBySource(tenantId, nodeId, System.currentTimeMillis());
        for (List<AssetWikiLinkEntity> chunk : BatchUtils.partition(linksToInsert, BatchUtils.DEFAULT_BATCH_SIZE)) {
            assetWikiLinkMapper.batchInsertLinks(chunk);
        }

        // 4. Resolve previous open lint issues on this node, then record new contradictions & ripple STALE to downstream dependents!
        assetLintIssueMapper.resolveOpenByPrimaryNode(tenantId, nodeId, "compiler");

        Long firstConflictPeerId = conflictedOrSupersededTargetIds.isEmpty()
                ? 0L
                : conflictedOrSupersededTargetIds.iterator().next();
        for (String cNote : result.contradictionNotes()) {
            AssetLintIssueEntity issue = new AssetLintIssueEntity();
            issue.setTenantId(tenantId);
            issue.setPrimaryNodeId(nodeId);
            issue.setRelatedNodeId(firstConflictPeerId);
            issue.setIssueType(LintIssueType.FACT_CONTRADICTION.getCode());
            issue.setSeverity(1);
            issue.setDetailMsg(cNote);
            issue.setCreatedBy("compiler:" + result.providerUsed());
            issue.setUpdatedBy("compiler:" + result.providerUsed());
            lintIssues.add(issue);
        }

        // Ripple STALE status to downstream materials/artifacts referencing superseded/conflicted specs in O(1) batch SQL!
        if (!conflictedOrSupersededTargetIds.isEmpty()) {
            List<Long> targetList = new ArrayList<>(conflictedOrSupersededTargetIds);
            List<AssetWikiLinkEntity> relatedEdges = assetWikiLinkMapper.selectBidirectionalByNodeIds(tenantId, targetList, 500);
            Set<Long> downstreamStaleIds = new LinkedHashSet<>();
            for (AssetWikiLinkEntity edge : relatedEdges) {
                if (conflictedOrSupersededTargetIds.contains(edge.getTargetNodeId())
                        && !edge.getSourceNodeId().equals(nodeId)
                        && !conflictedOrSupersededTargetIds.contains(edge.getSourceNodeId())) {
                    downstreamStaleIds.add(edge.getSourceNodeId());
                    AssetLintIssueEntity staleIssue = new AssetLintIssueEntity();
                    staleIssue.setTenantId(tenantId);
                    staleIssue.setPrimaryNodeId(edge.getSourceNodeId());
                    staleIssue.setRelatedNodeId(nodeId);
                    staleIssue.setIssueType(LintIssueType.UPSTREAM_STALE.getCode());
                    staleIssue.setSeverity(2);
                    staleIssue.setDetailMsg("上游依赖规范已被《" + snapshotNode.getTitle() + "》更新或标记冲突，当前下游资产需重编译校验");
                    staleIssue.setCreatedBy("compiler:" + result.providerUsed());
                    staleIssue.setUpdatedBy("compiler:" + result.providerUsed());
                    lintIssues.add(staleIssue);
                }
            }
            if (!downstreamStaleIds.isEmpty()) {
                for (List<Long> idChunk : BatchUtils.partition(new ArrayList<>(downstreamStaleIds), BatchUtils.DEFAULT_BATCH_SIZE)) {
                    assetNodeMapper.batchUpdateStatus(tenantId, idChunk, CompileStatus.STALE.getCode(), "compiler");
                }
            }
        }

        for (List<AssetLintIssueEntity> issueChunk : BatchUtils.partition(lintIssues, BatchUtils.DEFAULT_BATCH_SIZE)) {
            assetLintIssueMapper.batchInsertIssues(issueChunk);
        }

        // 5. Mark outbox DONE & write audit log
        outboxEventMapper.markDone(outboxId);
        appendLog(tenantId, nodeId, 2, "compiler:" + result.providerUsed(),
                "完成 Wiki 编译 [" + finalStatus.getNameCode() + "]，建立图谱边 " + linksToInsert.size()
                        + " 条，冲突/陈旧告警 " + lintIssues.size() + " 条");

        l0CatalogCache.invalidateTenantAfterCommit(tenantId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void markOutboxFailureTx(OutboxEventEntity event, int maxRetries, String errorMsg) {
        int nextRetryCount = event.getRetryCount() + 1;
        int nextStatus = nextRetryCount >= maxRetries ? 3 : 0; // 3 = FAILED, 0 = PENDING retry
        LocalDateTime nextRetryAt = LocalDateTime.now().plusSeconds(5L * (1L << Math.min(nextRetryCount, 5)));
        String safeMsg = errorMsg != null && errorMsg.length() > 240 ? errorMsg.substring(0, 240) : (errorMsg != null ? errorMsg : "error");
        outboxEventMapper.markRetryOrFailed(event.getId(), nextStatus, nextRetryCount, nextRetryAt, safeMsg);
    }

    @Transactional(rollbackFor = Exception.class)
    public WikiDtos.CommitArtifactResponse commitArtifactTx(WikiDtos.CommitArtifactRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();

        IdempotencyRecordEntity existingIdem = idempotencyRecordMapper.selectByKey(
                tenantId, "COMMIT_ARTIFACT", req.idempotencyKey());
        if (existingIdem != null) {
            AssetNodeEntity existing = assetNodeMapper.selectById(tenantId, existingIdem.getTargetEntityId());
            return new WikiDtos.CommitArtifactResponse(
                    existingIdem.getTargetEntityId(),
                    existing != null ? existing.getSlug() : "artifact-" + existingIdem.getTargetEntityId(),
                    0,
                    true
            );
        }

        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
        String parentPath = "/";
        int parentDepth = -1;
        if (req.parentId() > 0) {
            AssetNodeEntity parent = assetNodeMapper.selectById(tenantId, req.parentId());
            grantSnapshot.requireAccess(parent, PermBit.WRITE_INGEST);
            parentPath = parent.getMaterializedPath();
            parentDepth = parent.getDepth();
        } else {
            if ((grantSnapshot.effectivePermMask("/") & PermBit.WRITE_INGEST) != PermBit.WRITE_INGEST) {
                throw new BizException(ErrorCode.FORBIDDEN, "无权在根目录回写产物");
            }
        }

        String slug = "artifact-" + (System.currentTimeMillis() % 100000000L);
        String firstLine = req.markdownContent().lines()
                .map(String::trim)
                .filter(l -> !l.isEmpty() && !l.startsWith("#"))
                .findFirst()
                .orElse(req.title());
        if (firstLine.length() > 120) {
            firstLine = firstLine.substring(0, 120) + "...";
        }
        String l0 = "[AGENT_ARTIFACT] " + firstLine;
        String l1 = "- 产物标题：" + req.title() + "\n"
                + "- 溯源上游资产：" + (req.derivedFromSlugs() != null && !req.derivedFromSlugs().isEmpty()
                ? String.join(", ", req.derivedFromSlugs()) : "直接创作") + "\n"
                + "- 核心摘要：" + firstLine;

        AssetNodeEntity node = new AssetNodeEntity();
        node.setTenantId(tenantId);
        node.setParentId(req.parentId());
        node.setMaterializedPath(parentPath);
        node.setDepth(parentDepth + 1);
        node.setAssetType(AssetType.AGENT_ARTIFACT.getCode());
        node.setCompileStatus(CompileStatus.ACTIVE_VERIFIED.getCode());
        node.setSlug(slug);
        node.setTitle(req.title());
        node.setL0Summary(l0);
        node.setPrimaryColorHex("");
        node.setLatestRawId(0L);
        node.setTokenEstimateL0(BatchUtils.estimateTokens(req.title() + " " + l0));
        node.setTokenEstimateL1(BatchUtils.estimateTokens(l1));
        node.setTokenEstimateL2(BatchUtils.estimateTokens(req.markdownContent()));
        node.setCreatedBy(principal.userId());
        node.setUpdatedBy(principal.userId());
        assetNodeMapper.insertNode(node);

        String finalPath = parentPath + node.getId() + "/";
        assetNodeMapper.updateMaterializedPath(tenantId, node.getId(), finalPath);

        AssetNodeContentEntity content = new AssetNodeContentEntity();
        content.setNodeId(node.getId());
        content.setTenantId(tenantId);
        content.setL1Outline(l1);
        content.setL2CompiledMd(req.markdownContent());
        content.setSchemaVersion(1);
        content.setCompilerProvider("agent-writeback");
        content.setCreatedBy(principal.userId());
        content.setUpdatedBy(principal.userId());
        assetNodeContentMapper.upsertContent(content);

        // Batch-resolve derivedFromSlugs via uk_tenant_slug_del index IN query (zero full-catalog scan, zero N+1!)
        List<AssetWikiLinkEntity> derivedEdges = new ArrayList<>();
        if (req.derivedFromSlugs() != null && !req.derivedFromSlugs().isEmpty()) {
            List<String> distinctSlugs = new ArrayList<>(new LinkedHashSet<>(req.derivedFromSlugs()));
            List<AssetNodeEntity> matchedNodes = assetNodeMapper.selectBySlugs(tenantId, distinctSlugs);
            for (AssetNodeEntity candidate : matchedNodes) {
                if (!candidate.getId().equals(node.getId())) {
                    AssetWikiLinkEntity link = new AssetWikiLinkEntity();
                    link.setTenantId(tenantId);
                    link.setSourceNodeId(node.getId());
                    link.setTargetNodeId(candidate.getId());
                    link.setLinkType(LinkType.DERIVED_FROM.getCode());
                    link.setRelationNote("Agent 产物复利回写溯源");
                    link.setCreatedBy(principal.userId());
                    derivedEdges.add(link);
                }
            }
        }
        if (!derivedEdges.isEmpty()) {
            assetWikiLinkMapper.batchInsertLinks(derivedEdges);
        }

        IdempotencyRecordEntity idem = new IdempotencyRecordEntity();
        idem.setTenantId(tenantId);
        idem.setOperationCode("COMMIT_ARTIFACT");
        idem.setIdempotencyKey(req.idempotencyKey());
        idem.setTargetEntityId(node.getId());
        idempotencyRecordMapper.insertRecord(idem);

        appendLog(tenantId, node.getId(), 3, "agent:" + principal.userId(),
                "产物复利回写《" + req.title() + "》(slug=" + slug + ")，建立 DERIVED_FROM 溯源边 " + derivedEdges.size() + " 条");

        l0CatalogCache.invalidateTenantAfterCommit(tenantId);

        return new WikiDtos.CommitArtifactResponse(node.getId(), slug, derivedEdges.size(), false);
    }

    private void appendLog(long tenantId, long nodeId, int actionType, String actor, String summary) {
        AssetWikiLogEntity logEntity = new AssetWikiLogEntity();
        logEntity.setTenantId(tenantId);
        logEntity.setNodeId(nodeId);
        logEntity.setActionType(actionType);
        logEntity.setActor(actor);
        logEntity.setSummary(summary.length() > 500 ? summary.substring(0, 500) : summary);
        assetWikiLogMapper.insertLog(logEntity);
    }

    private static LinkType parseLinkType(String code) {
        if (code == null) {
            return LinkType.REFERENCES;
        }
        return switch (code.trim().toUpperCase()) {
            case "DERIVED_FROM" -> LinkType.DERIVED_FROM;
            case "CONTRADICTS" -> LinkType.CONTRADICTS;
            case "SUPERSEDES" -> LinkType.SUPERSEDES;
            default -> LinkType.REFERENCES;
        };
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return "0".repeat(64);
        }
    }
}

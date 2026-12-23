package site.jasoncai.assetwiki.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetFactClaimEntity;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;
import site.jasoncai.assetwiki.domain.AssetNodeContentEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetRawSourceEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLogEntity;
import site.jasoncai.assetwiki.domain.AuthorityTier;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.FreshnessStatus;
import site.jasoncai.assetwiki.domain.IdempotencyRecordEntity;
import site.jasoncai.assetwiki.domain.LinkType;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.domain.OutboxEventEntity;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.WikiLlmModels;
import site.jasoncai.assetwiki.mapper.AssetFactClaimMapper;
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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 纯本地数据库事务服务。
 * 红线约束（后端规范第 2 节）：
 * 本类每个 @Transactional 方法只执行本地 MySQL SQL，
 * 事务内禁止任何 HTTP / LLM / RPC / 文件 IO；
 * 缓存失效严格延后到 TransactionSynchronization.afterCommit。
 */
@Service
public class AssetIngestTxService {

    private final AssetNodeMapper assetNodeMapper;
    private final AssetNodeContentMapper assetNodeContentMapper;
    private final AssetRawSourceMapper assetRawSourceMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetFactClaimMapper assetFactClaimMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final OutboxEventMapper outboxEventMapper;
    private final IdempotencyRecordMapper idempotencyRecordMapper;
    private final PermissionTreeGuard permissionTreeGuard;
    private final L0CatalogCache l0CatalogCache;
    private final StalePropagationService stalePropagationService;
    private final int activePromptVersion;
    private final int defaultReviewIntervalDays;
    private final int conflictSlaDays;
    private final boolean blockOnUnhealthyUpstream;

    public AssetIngestTxService(AssetNodeMapper assetNodeMapper,
                                AssetNodeContentMapper assetNodeContentMapper,
                                AssetRawSourceMapper assetRawSourceMapper,
                                AssetWikiLinkMapper assetWikiLinkMapper,
                                AssetFactClaimMapper assetFactClaimMapper,
                                AssetLintIssueMapper assetLintIssueMapper,
                                AssetWikiLogMapper assetWikiLogMapper,
                                OutboxEventMapper outboxEventMapper,
                                IdempotencyRecordMapper idempotencyRecordMapper,
                                PermissionTreeGuard permissionTreeGuard,
                                L0CatalogCache l0CatalogCache,
                                StalePropagationService stalePropagationService,
                                @Value("${asset-wiki.anti-rot.active-prompt-version:1}") int activePromptVersion,
                                @Value("${asset-wiki.anti-rot.default-review-interval-days:90}") int defaultReviewIntervalDays,
                                @Value("${asset-wiki.anti-rot.conflict-quarantine-sla-days:7}") int conflictSlaDays,
                                @Value("${asset-wiki.anti-rot.writeback.block-on-unhealthy-upstream:true}") boolean blockOnUnhealthyUpstream) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetNodeContentMapper = assetNodeContentMapper;
        this.assetRawSourceMapper = assetRawSourceMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetFactClaimMapper = assetFactClaimMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.outboxEventMapper = outboxEventMapper;
        this.idempotencyRecordMapper = idempotencyRecordMapper;
        this.permissionTreeGuard = permissionTreeGuard;
        this.l0CatalogCache = l0CatalogCache;
        this.stalePropagationService = stalePropagationService;
        this.activePromptVersion = activePromptVersion;
        this.defaultReviewIntervalDays = defaultReviewIntervalDays;
        this.conflictSlaDays = conflictSlaDays;
        this.blockOnUnhealthyUpstream = blockOnUnhealthyUpstream;
    }

    @Transactional(rollbackFor = Exception.class)
    public WikiDtos.IngestAssetResponse ingestRawAssetTx(WikiDtos.IngestAssetRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();

        // 1. 幂等检查：同一 operation + key 直接返回既有结果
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

        // 2. 服务端校验父目录/空间写权限，不能信任前端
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

        // 3. 创建或按乐观锁更新目标 asset_node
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
            targetNode.setAuthorityTier(AuthorityTier.defaultForAssetType(req.assetType()).getCode());
            targetNode.setFreshnessStatus(FreshnessStatus.FRESH.getCode());
            targetNode.setReviewIntervalDays(defaultReviewIntervalDays);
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

        // 4. 写入不可变原始资料并记录内容哈希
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

        // 5. 若插入时显式声明了初始关系边（initialLinks），单次批量查目标节点并批量落边（user:* 边跨重编保留）
        int manualEdgeCount = 0;
        if (req.initialLinks() != null && !req.initialLinks().isEmpty()) {
            Set<Long> targetIdSet = new LinkedHashSet<>();
            for (WikiDtos.InitialLinkDraft draft : req.initialLinks()) {
                if (draft == null || draft.targetNodeId() == null) {
                    continue;
                }
                if (draft.targetNodeId().equals(targetNode.getId())) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "不能给节点创建指向自身的关系边");
                }
                targetIdSet.add(draft.targetNodeId());
            }
            if (!targetIdSet.isEmpty()) {
                List<AssetNodeEntity> targets = assetNodeMapper.selectByIds(tenantId, new ArrayList<>(targetIdSet));
                Map<Long, AssetNodeEntity> targetMap = new HashMap<>(targets.size() * 2);
                for (AssetNodeEntity t : targets) {
                    targetMap.put(t.getId(), t);
                }
                List<AssetWikiLinkEntity> manualLinks = new ArrayList<>();
                for (WikiDtos.InitialLinkDraft draft : req.initialLinks()) {
                    if (draft == null || draft.targetNodeId() == null) {
                        continue;
                    }
                    AssetNodeEntity peer = targetMap.get(draft.targetNodeId());
                    if (peer == null) {
                        throw new BizException(ErrorCode.NOT_FOUND, "初始连接的目标节点不存在: #" + draft.targetNodeId());
                    }
                    if (peer.getAssetType() != null && peer.getAssetType() == AssetType.SPACE.getCode()) {
                        throw new BizException(ErrorCode.BAD_REQUEST, "目录节点不能建立关系边: " + peer.getTitle());
                    }
                    grantSnapshot.requireAccess(peer, PermBit.DISCOVER_L0_L1);
                    LinkType lt = LinkType.fromNameCode(draft.linkType());
                    if (lt == null) {
                        throw new BizException(ErrorCode.BAD_REQUEST, "非法关系类型: " + draft.linkType());
                    }
                    String note = (draft.relationNote() == null || draft.relationNote().isBlank())
                            ? "插入时显式连接 · " + lt.getLabel()
                            : draft.relationNote().trim();

                    AssetWikiLinkEntity link = new AssetWikiLinkEntity();
                    link.setTenantId(tenantId);
                    link.setSourceNodeId(targetNode.getId());
                    link.setTargetNodeId(peer.getId());
                    link.setLinkType(lt.getCode());
                    link.setRelationNote(note);
                    link.setCreatedBy("user:" + principal.userId());
                    manualLinks.add(link);
                }
                if (!manualLinks.isEmpty()) {
                    assetWikiLinkMapper.batchInsertLinks(manualLinks);
                    manualEdgeCount = manualLinks.size();
                }
            }
        }

        // 6. 写入 Outbox 事件，交给异步编译流程
        OutboxEventEntity outbox = new OutboxEventEntity();
        outbox.setTenantId(tenantId);
        outbox.setEventType("COMPILE_ASSET");
        outbox.setAggregateId(targetNode.getId());
        outbox.setPayloadRefId(rawEntity.getId());
        outbox.setPreferredProvider(req.preferredProvider() != null ? req.preferredProvider().trim() : "");
        outboxEventMapper.insertEvent(outbox);

        // 7. 追加按时间演进的审计日志
        String modeLabel = isNewNode ? "新建节点并入库" : "既有节点追加原文";
        appendLog(tenantId, targetNode.getId(), 1, "user:" + principal.userId(),
                modeLabel + "《" + req.title() + "》(path=" + targetNode.getMaterializedPath()
                        + ", 预设连边=" + manualEdgeCount + " 条)，已投递 Outbox 编译队列");

        // 8. 缓存旁路：事务提交后再删除 L0 缓存，避免脏读
        l0CatalogCache.invalidateTenantAfterCommit(tenantId);

        WikiDtos.NodeInsertionTrace prelimTrace = new WikiDtos.NodeInsertionTrace(
                isNewNode ? "CREATED_NEW_NODE" : "APPENDED_RAW_VERSION",
                targetNode.getId(),
                targetNode.getSlug(),
                targetNode.getTitle(),
                AssetType.fromCode(targetNode.getAssetType()).getNameCode(),
                expectedVer + 1,
                targetNode.getParentId(),
                "",
                "",
                targetNode.getMaterializedPath(),
                targetNode.getDepth(),
                rawEntity.getId(),
                rawEntity.getSourceName(),
                List.of(),
                List.of(),
                List.of()
        );

        return new WikiDtos.IngestAssetResponse(
                targetNode.getId(),
                rawEntity.getId(),
                outbox.getId(),
                targetNode.getSlug(),
                CompileStatus.PENDING_COMPILE.getNameCode(),
                false,
                prelimTrace
        );
    }

    /**
     * 手动重编入口：复用该节点最新的不可变 raw source，只把节点重新置为待编译并投递 Outbox。
     * 不新增 raw 版本，也不改 title / assetType / 父目录；真正编译仍由 OutboxCompileService 在事务外执行。
     */
    @Transactional(rollbackFor = Exception.class)
    public WikiDtos.RecompileNodeResponse enqueueRecompileTx(long nodeId) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();

        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
        AssetNodeEntity node = assetNodeMapper.selectById(tenantId, nodeId);
        grantSnapshot.requireAccess(node, PermBit.WRITE_INGEST);

        if (node.getAssetType() != null && node.getAssetType() == AssetType.SPACE.getCode()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "目录节点没有可编译内容，不能重编");
        }
        if (node.getLatestRawId() == null || node.getLatestRawId() <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "节点没有可重编的原始资料");
        }

        AssetRawSourceEntity raw = assetRawSourceMapper.selectById(tenantId, node.getLatestRawId());
        if (raw == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "该节点最新原始资料不存在，无法重编");
        }

        int expectedVersion = node.getVersion() != null ? node.getVersion() : 0;
        int updated = assetNodeMapper.markPendingCompileWithVersion(
                tenantId, nodeId, raw.getId(), principal.userId(), expectedVersion);
        if (updated == 0) {
            throw new BizException(ErrorCode.CONFLICT_VERSION);
        }

        OutboxEventEntity outbox = new OutboxEventEntity();
        outbox.setTenantId(tenantId);
        outbox.setEventType("COMPILE_ASSET");
        outbox.setAggregateId(nodeId);
        outbox.setPayloadRefId(raw.getId());
        outbox.setPreferredProvider("");
        outboxEventMapper.insertEvent(outbox);

        appendLog(tenantId, nodeId, 2, "user:" + principal.userId(),
                "手动触发重新编译《" + node.getTitle() + "》(slug=" + node.getSlug()
                        + ")，复用 rawSourceId=" + raw.getId());
        l0CatalogCache.invalidateTenantAfterCommit(tenantId);

        return new WikiDtos.RecompileNodeResponse(
                nodeId,
                raw.getId(),
                outbox.getId(),
                node.getSlug(),
                CompileStatus.PENDING_COMPILE.getNameCode(),
                false
        );
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean tryClaimOutboxTx(long outboxId, int expectedVersion, int processingLeaseSeconds) {
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime lockedUntil = nowUtc.plusSeconds(Math.max(30, processingLeaseSeconds));
        return outboxEventMapper.claimWithVersion(outboxId, expectedVersion, nowUtc, lockedUntil) > 0;
    }

    @Transactional(rollbackFor = Exception.class)
    public void applyCompiledResultTx(long outboxId,
                                      String eventType,
                                      AssetNodeEntity snapshotNode,
                                      AssetRawSourceEntity rawSource,
                                      WikiLlmModels.WikiCompileResult result,
                                      List<CompileGroundingValidator.GroundedFactDraft> extractedFacts,
                                      List<AssetNodeEntity> tenantCatalogPeers) {
        long tenantId = snapshotNode.getTenantId();
        long nodeId = snapshotNode.getId();
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);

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
        int currentFreshness = snapshotNode.getFreshnessStatus() != null
                ? snapshotNode.getFreshnessStatus()
                : FreshnessStatus.FRESH.getCode();
        int finalFreshness = (currentFreshness == FreshnessStatus.EXPIRED.getCode()
                || currentFreshness == FreshnessStatus.SUPERSEDED.getCode())
                ? currentFreshness
                : FreshnessStatus.FRESH.getCode();

        String newFingerprint = FactFingerprintUtils.compute(result.primaryColorHex(), result.l1Outline());
        String oldFingerprint = snapshotNode.getFactFingerprint() != null ? snapshotNode.getFactFingerprint() : "";
        boolean substantiveChange = !oldFingerprint.isEmpty() && !oldFingerprint.equals(newFingerprint);

        int reviewDays = snapshotNode.getReviewIntervalDays() != null
                ? snapshotNode.getReviewIntervalDays()
                : defaultReviewIntervalDays;
        LocalDateTime nextReviewAt = reviewDays > 0 ? nowUtc.plusDays(reviewDays) : null;

        int tokenL0 = BatchUtils.estimateTokens(snapshotNode.getTitle() + " " + result.l0Summary());
        int tokenL1 = BatchUtils.estimateTokens(result.l1Outline());
        int tokenL2 = BatchUtils.estimateTokens(result.l2CompiledMd());

        // 1. 按乐观锁版本更新 asset_node（含事实指纹、新鲜度与复核时间）
        int updated = assetNodeMapper.updateCompiledWithVersion(
                tenantId,
                nodeId,
                finalStatus.getCode(),
                finalFreshness,
                result.l0Summary(),
                result.primaryColorHex() != null ? result.primaryColorHex() : "",
                newFingerprint,
                tokenL0,
                tokenL1,
                tokenL2,
                nowUtc,
                nextReviewAt,
                "compiler:" + result.providerUsed(),
                snapshotNode.getVersion()
        );
        if (updated == 0) {
            throw new BizException(ErrorCode.CONFLICT_VERSION, "Concurrent update detected while applying Wiki compile result");
        }

        // 2. upsert 独立大文本表 asset_node_content（含编译原文溯源与 prompt 版本）
        AssetNodeContentEntity content = new AssetNodeContentEntity();
        content.setNodeId(nodeId);
        content.setTenantId(tenantId);
        content.setL1Outline(result.l1Outline());
        content.setL2CompiledMd(result.l2CompiledMd());
        content.setSchemaVersion(1);
        content.setCompilerProvider(result.providerUsed());
        content.setCompiledRawId(rawSource != null && rawSource.getId() != null ? rawSource.getId() : 0L);
        content.setCompiledRawSha256(rawSource != null && rawSource.getContentSha256() != null ? rawSource.getContentSha256() : "");
        content.setCompilerModel(result.providerUsed());
        content.setPromptVersion(activePromptVersion);
        content.setCreatedBy("compiler:" + result.providerUsed());
        content.setUpdatedBy("compiler:" + result.providerUsed());
        assetNodeContentMapper.upsertContent(content);

        // 3. 只替换编译器创建的出边；Index 手动添加的关系边保留，避免重编覆盖人工维护的图
        long nowMs = System.currentTimeMillis();
        assetWikiLinkMapper.softDeleteCompilerOutgoingBySource(tenantId, nodeId, nowMs);
        for (List<AssetWikiLinkEntity> chunk : BatchUtils.partition(linksToInsert, BatchUtils.DEFAULT_BATCH_SIZE)) {
            assetWikiLinkMapper.batchInsertLinks(chunk);
        }

        // 3b. 同步替换该节点的结构化事实声明（asset_fact_claim），零循环单条 SQL
        assetFactClaimMapper.softDeleteByNode(tenantId, nodeId, nowMs);
        if (extractedFacts != null && !extractedFacts.isEmpty()) {
            long rawId = rawSource != null && rawSource.getId() != null ? rawSource.getId() : 0L;
            List<AssetFactClaimEntity> claimEntities = new ArrayList<>(extractedFacts.size());
            for (CompileGroundingValidator.GroundedFactDraft f : extractedFacts) {
                AssetFactClaimEntity c = new AssetFactClaimEntity();
                c.setTenantId(tenantId);
                c.setNodeId(nodeId);
                c.setSourceRawId(rawId);
                c.setFactType(f.factType().getCode());
                c.setFactKey(f.factKey());
                c.setFactValue(f.factValue());
                c.setNormalizedValue(f.normalizedValue());
                c.setEvidenceSpan(f.evidenceSpan());
                c.setCreatedBy("compiler:" + result.providerUsed());
                claimEntities.add(c);
            }
            for (List<AssetFactClaimEntity> chunk : BatchUtils.partition(claimEntities, BatchUtils.DEFAULT_BATCH_SIZE)) {
                assetFactClaimMapper.batchInsertClaims(chunk);
            }
        }

        // 4. 关闭该节点作为主节点的旧问题单，记录新的冲突工单（带 SLA 截止时间）
        assetLintIssueMapper.resolveOpenByPrimaryNode(tenantId, nodeId, "compiler");

        Long firstConflictPeerId = conflictedOrSupersededTargetIds.isEmpty()
                ? 0L
                : conflictedOrSupersededTargetIds.iterator().next();
        LocalDateTime slaDeadline = nowUtc.plusDays(Math.max(1, conflictSlaDays));
        for (String cNote : result.contradictionNotes()) {
            AssetLintIssueEntity issue = new AssetLintIssueEntity();
            issue.setTenantId(tenantId);
            issue.setPrimaryNodeId(nodeId);
            issue.setRelatedNodeId(firstConflictPeerId);
            issue.setRootCauseNodeId(nodeId);
            issue.setPropagationHop(0);
            issue.setIssueType(LintIssueType.FACT_CONTRADICTION.getCode());
            issue.setSeverity(1);
            issue.setDetailMsg(cNote);
            issue.setSlaDeadlineAt(slaDeadline);
            issue.setCreatedBy("compiler:" + result.providerUsed());
            issue.setUpdatedBy("compiler:" + result.providerUsed());
            lintIssues.add(issue);
        }
        for (List<AssetLintIssueEntity> issueChunk : BatchUtils.partition(lintIssues, BatchUtils.DEFAULT_BATCH_SIZE)) {
            assetLintIssueMapper.batchInsertIssues(issueChunk);
        }

        // 5. 防线 3：有界多跳 BFS 传播（冲突/替代波及，或既有节点事实指纹发生实质变化时触发）
        Set<Long> propagationSeeds = new LinkedHashSet<>(conflictedOrSupersededTargetIds);
        if (substantiveChange) {
            propagationSeeds.add(nodeId);
        }
        StalePropagationService.PropagationOutcome propOutcome = new StalePropagationService.PropagationOutcome(0, 0, Map.of());
        if (!propagationSeeds.isEmpty()) {
            boolean isAutoHealRecompile = StalePropagationService.EVENT_RECOMPILE_STALE.equals(eventType);
            boolean allowAutoHeal = !hasContradiction && !isAutoHealRecompile;
            propOutcome = stalePropagationService.propagateInTx(
                    tenantId,
                    nodeId,
                    snapshotNode.getTitle(),
                    propagationSeeds,
                    "compiler:" + result.providerUsed(),
                    allowAutoHeal
            );
        }

        // 6. 标记 Outbox 事件 DONE 并写入审计日志
        outboxEventMapper.markDone(outboxId);
        appendLog(tenantId, nodeId, 2, "compiler:" + result.providerUsed(),
                "完成 Wiki 编译 [" + finalStatus.getNameCode() + "]，建立图谱边 " + linksToInsert.size()
                        + " 条，冲突告警 " + lintIssues.size() + " 条，多跳波及下游 " + propOutcome.impactedCount()
                        + " 个（自愈入队 " + propOutcome.autoHealEnqueuedCount() + " 个）");

        l0CatalogCache.invalidateTenantAfterCommit(tenantId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void markOutboxFailureTx(OutboxEventEntity event, int maxRetries, String errorMsg) {
        int nextRetryCount = event.getRetryCount() + 1;
        int nextStatus = nextRetryCount >= maxRetries ? 3 : 0; // 3 = FAILED，0 = PENDING 等待重试
        // 统一使用 UTC 时间，与 MySQL CURRENT_TIMESTAMP(3) (serverTimezone=UTC) 严格对齐
        LocalDateTime nextRetryAt = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(5L * (1L << Math.min(nextRetryCount, 5)));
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

        // 防线 2：回写前批量校验上游资产健康度（单条 IN SQL，零 N+1），阻断基于冲突/过期/隔离资产的回声室污染
        List<AssetNodeEntity> matchedUpstreamNodes = List.of();
        List<AssetNodeEntity> unhealthyUpstreams = new ArrayList<>();
        if (req.derivedFromSlugs() != null && !req.derivedFromSlugs().isEmpty()) {
            List<String> distinctSlugs = new ArrayList<>(new LinkedHashSet<>(req.derivedFromSlugs()));
            matchedUpstreamNodes = assetNodeMapper.selectBySlugs(tenantId, distinctSlugs);
            for (AssetNodeEntity up : matchedUpstreamNodes) {
                int cStatus = up.getCompileStatus() != null ? up.getCompileStatus() : CompileStatus.ACTIVE_VERIFIED.getCode();
                int fStatus = up.getFreshnessStatus() != null ? up.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
                boolean unhealthy = cStatus == CompileStatus.CONFLICT_DETECTED.getCode()
                        || fStatus == FreshnessStatus.EXPIRED.getCode()
                        || fStatus == FreshnessStatus.QUARANTINED.getCode();
                if (unhealthy) {
                    unhealthyUpstreams.add(up);
                }
            }
        }
        boolean allowQuarantined = Boolean.TRUE.equals(req.allowQuarantinedDraft());
        if (!unhealthyUpstreams.isEmpty() && blockOnUnhealthyUpstream && !allowQuarantined) {
            List<String> badSlugs = unhealthyUpstreams.stream().map(AssetNodeEntity::getSlug).toList();
            throw new BizException(ErrorCode.UPSTREAM_UNHEALTHY,
                    "拒绝回写：溯源上游存在未消解冲突、已过期或已隔离资产 " + badSlugs
                            + "（如需强制落入隔离草稿层，请显式传入 allowQuarantinedDraft=true）");
        }

        String slug = "artifact-" + Long.toUnsignedString(System.currentTimeMillis(), 36)
                + "-" + UUID.randomUUID().toString().substring(0, 8);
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

        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        int artifactFreshness = unhealthyUpstreams.isEmpty()
                ? FreshnessStatus.FRESH.getCode()
                : FreshnessStatus.QUARANTINED.getCode();

        AssetNodeEntity node = new AssetNodeEntity();
        node.setTenantId(tenantId);
        node.setParentId(req.parentId());
        node.setMaterializedPath(parentPath);
        node.setDepth(parentDepth + 1);
        node.setAssetType(AssetType.AGENT_ARTIFACT.getCode());
        node.setCompileStatus(CompileStatus.ACTIVE_VERIFIED.getCode());
        node.setAuthorityTier(AuthorityTier.DRAFT_ARTIFACT.getCode());
        node.setFreshnessStatus(artifactFreshness);
        node.setFactFingerprint(FactFingerprintUtils.compute("", l1));
        node.setReviewIntervalDays(defaultReviewIntervalDays);
        node.setLastVerifiedAt(nowUtc);
        node.setNextReviewAt(defaultReviewIntervalDays > 0 ? nowUtc.plusDays(defaultReviewIntervalDays) : null);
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
        content.setCompiledRawId(0L);
        content.setCompiledRawSha256("");
        content.setCompilerModel("agent-writeback");
        content.setPromptVersion(activePromptVersion);
        content.setCreatedBy(principal.userId());
        content.setUpdatedBy(principal.userId());
        assetNodeContentMapper.upsertContent(content);

        // 复用上方批量查出的 matchedUpstreamNodes 建立 DERIVED_FROM 溯源边，零额外 SQL
        List<AssetWikiLinkEntity> derivedEdges = new ArrayList<>();
        for (AssetNodeEntity candidate : matchedUpstreamNodes) {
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
        if (!derivedEdges.isEmpty()) {
            assetWikiLinkMapper.batchInsertLinks(derivedEdges);
        }
        if (!unhealthyUpstreams.isEmpty()) {
            AssetLintIssueEntity issue = new AssetLintIssueEntity();
            issue.setTenantId(tenantId);
            issue.setPrimaryNodeId(node.getId());
            issue.setRelatedNodeId(unhealthyUpstreams.get(0).getId());
            issue.setRootCauseNodeId(unhealthyUpstreams.get(0).getId());
            issue.setPropagationHop(1);
            issue.setIssueType(LintIssueType.STALE_DERIVATION.getCode());
            issue.setSeverity(2);
            issue.setDetailMsg("回写产物依赖了不健康上游《" + unhealthyUpstreams.get(0).getTitle() + "》，已自动落入隔离草稿层");
            issue.setCreatedBy("writeback-gate");
            issue.setUpdatedBy("writeback-gate");
            assetLintIssueMapper.batchInsertIssues(List.of(issue));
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

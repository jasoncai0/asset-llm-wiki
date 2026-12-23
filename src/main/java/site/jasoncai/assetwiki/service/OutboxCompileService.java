package site.jasoncai.assetwiki.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;
import site.jasoncai.assetwiki.domain.AssetNodeContentEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetRawSourceEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.AuthorityTier;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.FreshnessStatus;
import site.jasoncai.assetwiki.domain.LinkType;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.domain.OutboxEventEntity;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.LlmProvider;
import site.jasoncai.assetwiki.llm.LlmProviderRouter;
import site.jasoncai.assetwiki.llm.WikiLlmModels;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeContentMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetRawSourceMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.OutboxEventMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Outbox 编译编排服务。
 * 注意：本类方法不直接加 @Transactional，避免把 LLM 调用包进数据库事务：
 * 第 1 步：短事务认领待编译事件；
 * 第 2 步：事务外批量读取已有资产 L0 摘要与 L1 大纲，并调用 DeepSeek/确定性引擎编译；
 * 第 3 步：短事务落库编译结果（乐观锁 + afterCommit 失效缓存）。
 */
@Service
public class OutboxCompileService {

    private static final Logger log = LoggerFactory.getLogger(OutboxCompileService.class);

    private final OutboxEventMapper outboxEventMapper;
    private final AssetNodeMapper assetNodeMapper;
    private final AssetNodeContentMapper assetNodeContentMapper;
    private final AssetRawSourceMapper assetRawSourceMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetIngestTxService ingestTxService;
    private final LlmProviderRouter llmProviderRouter;
    private final CompileGroundingValidator compileGroundingValidator;
    private final boolean pollEnabled;
    private final int batchSize;
    private final int maxRetries;
    private final int processingLeaseSeconds;

    public OutboxCompileService(OutboxEventMapper outboxEventMapper,
                                AssetNodeMapper assetNodeMapper,
                                AssetNodeContentMapper assetNodeContentMapper,
                                AssetRawSourceMapper assetRawSourceMapper,
                                AssetWikiLinkMapper assetWikiLinkMapper,
                                AssetLintIssueMapper assetLintIssueMapper,
                                AssetIngestTxService ingestTxService,
                                LlmProviderRouter llmProviderRouter,
                                CompileGroundingValidator compileGroundingValidator,
                                @Value("${asset-wiki.outbox.poll-enabled:true}") boolean pollEnabled,
                                @Value("${asset-wiki.outbox.batch-size:20}") int batchSize,
                                @Value("${asset-wiki.outbox.max-retries:3}") int maxRetries,
                                @Value("${asset-wiki.outbox.processing-lease-seconds:180}") int processingLeaseSeconds) {
        this.outboxEventMapper = outboxEventMapper;
        this.assetNodeMapper = assetNodeMapper;
        this.assetNodeContentMapper = assetNodeContentMapper;
        this.assetRawSourceMapper = assetRawSourceMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.ingestTxService = ingestTxService;
        this.llmProviderRouter = llmProviderRouter;
        this.compileGroundingValidator = compileGroundingValidator;
        this.pollEnabled = pollEnabled;
        this.batchSize = batchSize;
        this.maxRetries = maxRetries;
        this.processingLeaseSeconds = Math.max(30, processingLeaseSeconds);
    }

    public WikiDtos.IngestAssetResponse ingestAndOptionallyCompile(WikiDtos.IngestAssetRequest req) {
        WikiDtos.IngestAssetResponse resp = ingestTxService.ingestRawAssetTx(req);
        long tenantId = PrincipalContext.required().tenantId();
        String opMode = resp.deduplicatedByIdempotency()
                ? "DEDUPLICATED"
                : (resp.insertionTrace() != null ? resp.insertionTrace().operationMode() : "CREATED_NEW_NODE");

        if (req.compileImmediately() && !resp.deduplicatedByIdempotency() && resp.outboxEventId() > 0) {
            drainPendingBatch(batchSize);
        }

        AssetNodeEntity refreshed = assetNodeMapper.selectById(tenantId, resp.nodeId());
        if (refreshed == null) {
            return resp;
        }
        WikiDtos.NodeInsertionTrace fullTrace = assembleInsertionTrace(
                tenantId, refreshed, resp.rawSourceId(), req.sourceName(), opMode);
        return new WikiDtos.IngestAssetResponse(
                resp.nodeId(),
                resp.rawSourceId(),
                resp.outboxEventId(),
                refreshed.getSlug(),
                CompileStatus.fromCode(refreshed.getCompileStatus()).getNameCode(),
                resp.deduplicatedByIdempotency(),
                fullTrace
        );
    }

    /**
     * 批量组装节点插入与图谱连接回执（固定 O(1) 批量 SQL，零循环单点查库）。
     */
    private WikiDtos.NodeInsertionTrace assembleInsertionTrace(long tenantId,
                                                               AssetNodeEntity node,
                                                               long rawSourceId,
                                                               String sourceName,
                                                               String operationMode) {
        List<AssetWikiLinkEntity> links = assetWikiLinkMapper.selectBidirectionalByNodeIds(
                tenantId, List.of(node.getId()), 100);
        List<AssetLintIssueEntity> openIssues = assetLintIssueMapper.selectOpenIssuesKeyset(tenantId, 0L, 100);

        Set<Long> lookupIds = new LinkedHashSet<>();
        if (node.getParentId() != null && node.getParentId() > 0) {
            lookupIds.add(node.getParentId());
        }
        for (AssetWikiLinkEntity l : links) {
            lookupIds.add(l.getSourceNodeId().equals(node.getId()) ? l.getTargetNodeId() : l.getSourceNodeId());
        }
        for (AssetLintIssueEntity iss : openIssues) {
            if (iss.getRelatedNodeId() != null && iss.getRelatedNodeId().equals(node.getId())) {
                lookupIds.add(iss.getPrimaryNodeId());
            }
        }

        Map<Long, AssetNodeEntity> peerMap = new HashMap<>();
        if (!lookupIds.isEmpty()) {
            for (AssetNodeEntity p : assetNodeMapper.selectByIds(tenantId, new ArrayList<>(lookupIds))) {
                peerMap.put(p.getId(), p);
            }
        }

        AssetNodeEntity parent = (node.getParentId() != null && node.getParentId() > 0)
                ? peerMap.get(node.getParentId())
                : null;

        List<WikiDtos.ConnectedEdgeTrace> edgeTraces = new ArrayList<>(links.size());
        for (AssetWikiLinkEntity l : links) {
            boolean outbound = l.getSourceNodeId().equals(node.getId());
            long peerId = outbound ? l.getTargetNodeId() : l.getSourceNodeId();
            AssetNodeEntity peer = peerMap.get(peerId);
            LinkType lt = LinkType.fromCode(l.getLinkType());
            String origin = (l.getCreatedBy() != null && l.getCreatedBy().startsWith("user:"))
                    ? "USER_DECLARED"
                    : "COMPILER_PARSED";
            edgeTraces.add(new WikiDtos.ConnectedEdgeTrace(
                    l.getId(),
                    outbound ? "OUTBOUND" : "INBOUND",
                    peerId,
                    peer != null ? peer.getSlug() : "node-" + peerId,
                    peer != null ? peer.getTitle() : "#" + peerId,
                    lt.getNameCode(),
                    lt.getLabel(),
                    origin,
                    l.getRelationNote()
            ));
        }

        List<String> conflictMsgs = new ArrayList<>();
        List<WikiDtos.CascadedNodeTrace> cascadedNodes = new ArrayList<>();
        for (AssetLintIssueEntity iss : openIssues) {
            if (iss.getIssueType() == LintIssueType.FACT_CONTRADICTION.getCode()
                    && iss.getPrimaryNodeId().equals(node.getId())) {
                conflictMsgs.add(iss.getDetailMsg());
            } else if (iss.getIssueType() == LintIssueType.UPSTREAM_STALE.getCode()
                    && iss.getRelatedNodeId() != null
                    && iss.getRelatedNodeId().equals(node.getId())) {
                AssetNodeEntity downstream = peerMap.get(iss.getPrimaryNodeId());
                if (downstream != null) {
                    cascadedNodes.add(new WikiDtos.CascadedNodeTrace(
                            downstream.getId(),
                            downstream.getSlug(),
                            downstream.getTitle(),
                            CompileStatus.fromCode(downstream.getCompileStatus()).getNameCode(),
                            iss.getDetailMsg()
                    ));
                }
            }
        }

        return new WikiDtos.NodeInsertionTrace(
                operationMode,
                node.getId(),
                node.getSlug(),
                node.getTitle(),
                AssetType.fromCode(node.getAssetType()).getNameCode(),
                node.getVersion() != null ? node.getVersion() : 1,
                node.getParentId() != null ? node.getParentId() : 0L,
                parent != null ? parent.getSlug() : "root",
                parent != null ? parent.getTitle() : "租户根空间",
                node.getMaterializedPath(),
                node.getDepth() != null ? node.getDepth() : 0,
                rawSourceId,
                sourceName != null ? sourceName : "",
                edgeTraces,
                cascadedNodes,
                conflictMsgs
        );
    }

    /**
     * 手动重编：复用最新 raw，先做短事务置 PENDING + 投递 Outbox，再按需同步消费一批事件。
     * compileImmediately=true 时消费的是当前 pending 批次，不保证只编译当前节点。
     */
    public WikiDtos.RecompileNodeResponse recompileNode(long nodeId, boolean compileImmediately) {
        WikiDtos.RecompileNodeResponse enqueued = ingestTxService.enqueueRecompileTx(nodeId);
        if (!compileImmediately || enqueued.outboxEventId() <= 0) {
            return enqueued;
        }

        drainPendingBatch(batchSize);
        AssetNodeEntity refreshed = assetNodeMapper.selectById(
                PrincipalContext.required().tenantId(), nodeId);
        if (refreshed == null) {
            return enqueued;
        }
        return new WikiDtos.RecompileNodeResponse(
                enqueued.nodeId(),
                enqueued.rawSourceId(),
                enqueued.outboxEventId(),
                enqueued.slug(),
                CompileStatus.fromCode(refreshed.getCompileStatus()).getNameCode(),
                true
        );
    }

    @Scheduled(fixedDelayString = "${asset-wiki.outbox.poll-interval-ms:1500}")
    public void scheduledPoll() {
        if (!pollEnabled) {
            return;
        }
        drainPendingBatch(batchSize);
    }

    public int drainPendingBatch(int limit) {
        List<OutboxEventEntity> pending = outboxEventMapper.selectPendingBatch(Math.min(Math.max(1, limit), 100));
        int processed = 0;
        for (OutboxEventEntity event : pending) {
            if (!ingestTxService.tryClaimOutboxTx(event.getId(), event.getVersion(), processingLeaseSeconds)) {
                continue;
            }
            try {
                compileClaimedEvent(event);
                processed++;
            } catch (Exception ex) {
                log.warn("Outbox compile eventId={} nodeId={} failed: {}",
                        event.getId(), event.getAggregateId(), ex.getMessage());
                ingestTxService.markOutboxFailureTx(event, maxRetries, ex.getMessage());
            }
        }
        return processed;
    }

    private void compileClaimedEvent(OutboxEventEntity event) {
        long tenantId = event.getTenantId();
        AssetNodeEntity targetNode = assetNodeMapper.selectById(tenantId, event.getAggregateId());
        if (targetNode == null) {
            ingestTxService.markOutboxFailureTx(event, maxRetries, "Target node missing");
            return;
        }
        AssetRawSourceEntity rawSource = assetRawSourceMapper.selectById(tenantId, event.getPayloadRefId());
        if (rawSource == null) {
            ingestTxService.markOutboxFailureTx(event, maxRetries, "Raw source missing");
            return;
        }

        // Keyset 分页扫描全租户目录（消除旧版 200 节点硬截断盲区），并按权威层 + 同目录优先挑选 Top 50 Peer 加载 L1
        List<AssetNodeEntity> catalogNodes = new ArrayList<>();
        long scanCursor = 0L;
        final int scanPageSize = 500;
        while (true) {
            List<AssetNodeEntity> page = assetNodeMapper.selectTenantCatalogKeyset(tenantId, scanCursor, scanPageSize);
            if (page.isEmpty()) {
                break;
            }
            catalogNodes.addAll(page);
            scanCursor = page.get(page.size() - 1).getId();
            if (page.size() < scanPageSize || catalogNodes.size() >= 5000) {
                break;
            }
        }

        // 查询已被显式 SUPERSEDES（版本替代）的旧节点集合，避免已解冲突替代的旧规范在后续重编译时再次触发假冲突
        Set<Long> supersededNodeIds = new HashSet<>(assetWikiLinkMapper.selectSupersededTargetIds(tenantId, 500));
        Set<String> validTenantSlugs = new HashSet<>(catalogNodes.size() * 2);
        for (AssetNodeEntity n : catalogNodes) {
            validTenantSlugs.add(n.getSlug());
        }

        // 防线 2：编译 Peer 上下文净化 — 物理剔除隔离草稿(>=DRAFT_ARTIFACT)及过期/已替代/已隔离节点，CANONICAL + 同父目录优先
        List<AssetNodeEntity> eligiblePeers = new ArrayList<>();
        for (AssetNodeEntity peer : catalogNodes) {
            if (peer.getAssetType() == AssetType.SPACE.getCode() || peer.getId().equals(targetNode.getId())) {
                continue;
            }
            int tier = peer.getAuthorityTier() != null ? peer.getAuthorityTier() : AuthorityTier.VERIFIED_DERIVED.getCode();
            int freshness = peer.getFreshnessStatus() != null ? peer.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
            boolean isDraftOrArchive = tier >= AuthorityTier.DRAFT_ARTIFACT.getCode();
            boolean isRotten = freshness == FreshnessStatus.EXPIRED.getCode()
                    || freshness == FreshnessStatus.SUPERSEDED.getCode()
                    || freshness == FreshnessStatus.QUARANTINED.getCode();
            if (isDraftOrArchive || isRotten) {
                continue;
            }
            eligiblePeers.add(peer);
        }
        long targetParentId = targetNode.getParentId() != null ? targetNode.getParentId() : 0L;
        eligiblePeers.sort(Comparator
                .comparingInt((AssetNodeEntity p) -> p.getAuthorityTier() != null ? p.getAuthorityTier() : 2)
                .thenComparingInt(p -> (p.getParentId() != null && p.getParentId() == targetParentId) ? 0 : 1)
                .thenComparingLong(AssetNodeEntity::getId));

        List<AssetNodeEntity> topPeers = eligiblePeers.size() > 50
                ? eligiblePeers.subList(0, 50)
                : eligiblePeers;
        List<Long> contentCandidateIds = topPeers.stream().map(AssetNodeEntity::getId).toList();
        Map<Long, String> l1ByNodeId = new HashMap<>();
        if (!contentCandidateIds.isEmpty()) {
            List<AssetNodeContentEntity> outlines = assetNodeContentMapper.selectL1OutlineByNodeIds(
                    tenantId, contentCandidateIds);
            for (AssetNodeContentEntity c : outlines) {
                l1ByNodeId.put(c.getNodeId(), c.getL1Outline());
            }
        }

        List<WikiLlmModels.CatalogPeerSummary> peerSummaries = new ArrayList<>(topPeers.size());
        for (AssetNodeEntity peer : topPeers) {
            boolean isSuperseded = supersededNodeIds.contains(peer.getId());
            peerSummaries.add(new WikiLlmModels.CatalogPeerSummary(
                    peer.getId(),
                    peer.getSlug(),
                    peer.getTitle(),
                    AssetType.fromCode(peer.getAssetType()).getNameCode(),
                    isSuperseded ? "[已由新版替代] " + peer.getL0Summary() : peer.getL0Summary(),
                    isSuperseded ? "" : peer.getPrimaryColorHex(),
                    l1ByNodeId.getOrDefault(peer.getId(), "")
            ));
        }

        WikiLlmModels.WikiCompileContext compileCtx = new WikiLlmModels.WikiCompileContext(
                tenantId,
                targetNode.getId(),
                targetNode.getSlug(),
                targetNode.getTitle(),
                AssetType.fromCode(targetNode.getAssetType()).getNameCode(),
                rawSource.getSourceName(),
                rawSource.getRawText(),
                peerSummaries
        );

        // LLM 编译与确定性 Grounding 校验在数据库事务之外执行
        LlmProvider provider = llmProviderRouter.resolve(event.getPreferredProvider());
        WikiLlmModels.WikiCompileResult rawResult = provider.compileAsset(compileCtx);
        CompileGroundingValidator.ValidatedResult validated = compileGroundingValidator.validate(
                rawSource.getRawText(), rawResult, validTenantSlugs);
        if (!validated.groundingWarnings().isEmpty()) {
            log.info("Compile grounding adjusted nodeId={} warnings={}", targetNode.getId(), validated.groundingWarnings());
        }

        // 在带乐观锁的短事务内落库编译结果、通用事实声明与多跳血缘传播
        ingestTxService.applyCompiledResultTx(
                event.getId(), event.getEventType(), targetNode, rawSource,
                validated.result(), validated.extractedFacts(), catalogNodes);
    }
}

package site.jasoncai.assetwiki.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import site.jasoncai.assetwiki.domain.AssetNodeContentEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetRawSourceEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.OutboxEventEntity;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.LlmProvider;
import site.jasoncai.assetwiki.llm.LlmProviderRouter;
import site.jasoncai.assetwiki.llm.WikiLlmModels;
import site.jasoncai.assetwiki.mapper.AssetNodeContentMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetRawSourceMapper;
import site.jasoncai.assetwiki.mapper.OutboxEventMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Outbox Compilation Orchestrator.
 * IMPORTANT: No @Transactional on methods here!
 * Step 1: Short Tx-Claim
 * Step 2: Non-transactional batch read of L0 catalog & L1 peer outlines + DeepSeek/Deterministic LLM call
 * Step 3: Short Tx-ApplyCompile (with optimistic lock & afterCommit cache eviction)
 */
@Service
public class OutboxCompileService {

    private static final Logger log = LoggerFactory.getLogger(OutboxCompileService.class);

    private final OutboxEventMapper outboxEventMapper;
    private final AssetNodeMapper assetNodeMapper;
    private final AssetNodeContentMapper assetNodeContentMapper;
    private final AssetRawSourceMapper assetRawSourceMapper;
    private final AssetIngestTxService ingestTxService;
    private final LlmProviderRouter llmProviderRouter;
    private final boolean pollEnabled;
    private final int batchSize;
    private final int maxRetries;

    public OutboxCompileService(OutboxEventMapper outboxEventMapper,
                                AssetNodeMapper assetNodeMapper,
                                AssetNodeContentMapper assetNodeContentMapper,
                                AssetRawSourceMapper assetRawSourceMapper,
                                AssetIngestTxService ingestTxService,
                                LlmProviderRouter llmProviderRouter,
                                @Value("${asset-wiki.outbox.poll-enabled:true}") boolean pollEnabled,
                                @Value("${asset-wiki.outbox.batch-size:20}") int batchSize,
                                @Value("${asset-wiki.outbox.max-retries:3}") int maxRetries) {
        this.outboxEventMapper = outboxEventMapper;
        this.assetNodeMapper = assetNodeMapper;
        this.assetNodeContentMapper = assetNodeContentMapper;
        this.assetRawSourceMapper = assetRawSourceMapper;
        this.ingestTxService = ingestTxService;
        this.llmProviderRouter = llmProviderRouter;
        this.pollEnabled = pollEnabled;
        this.batchSize = batchSize;
        this.maxRetries = maxRetries;
    }

    public WikiDtos.IngestAssetResponse ingestAndOptionallyCompile(WikiDtos.IngestAssetRequest req) {
        WikiDtos.IngestAssetResponse resp = ingestTxService.ingestRawAssetTx(req);
        if (req.compileImmediately() && !resp.deduplicatedByIdempotency() && resp.outboxEventId() > 0) {
            drainPendingBatch(batchSize);
            AssetNodeEntity refreshed = assetNodeMapper.selectById(
                    site.jasoncai.assetwiki.auth.PrincipalContext.required().tenantId(), resp.nodeId());
            if (refreshed != null) {
                return new WikiDtos.IngestAssetResponse(
                        resp.nodeId(),
                        resp.rawSourceId(),
                        resp.outboxEventId(),
                        resp.slug(),
                        site.jasoncai.assetwiki.domain.CompileStatus.fromCode(refreshed.getCompileStatus()).getNameCode(),
                        false
                );
            }
        }
        return resp;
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
            if (!ingestTxService.tryClaimOutboxTx(event.getId(), event.getVersion())) {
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

        // Batch load existing catalog L0 + L1 outlines in 2 constant SQL queries (zero N+1!)
        List<AssetNodeEntity> catalogNodes = assetNodeMapper.selectTenantCatalogKeyset(tenantId, 0L, 200);
        List<Long> contentCandidateIds = new ArrayList<>();
        for (AssetNodeEntity n : catalogNodes) {
            if (n.getAssetType() != AssetType.SPACE.getCode() && !n.getId().equals(targetNode.getId())) {
                contentCandidateIds.add(n.getId());
            }
        }

        Map<Long, String> l1ByNodeId = new HashMap<>();
        if (!contentCandidateIds.isEmpty()) {
            List<AssetNodeContentEntity> outlines = assetNodeContentMapper.selectL1OutlineByNodeIds(
                    tenantId, contentCandidateIds.subList(0, Math.min(50, contentCandidateIds.size())));
            for (AssetNodeContentEntity c : outlines) {
                l1ByNodeId.put(c.getNodeId(), c.getL1Outline());
            }
        }

        List<WikiLlmModels.CatalogPeerSummary> peerSummaries = new ArrayList<>();
        for (AssetNodeEntity peer : catalogNodes) {
            if (peer.getAssetType() == AssetType.SPACE.getCode()) {
                continue;
            }
            peerSummaries.add(new WikiLlmModels.CatalogPeerSummary(
                    peer.getId(),
                    peer.getSlug(),
                    peer.getTitle(),
                    AssetType.fromCode(peer.getAssetType()).getNameCode(),
                    peer.getL0Summary(),
                    peer.getPrimaryColorHex(),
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

        // Execute LLM compilation strictly OUTSIDE any DB transaction
        LlmProvider provider = llmProviderRouter.resolve(event.getPreferredProvider());
        WikiLlmModels.WikiCompileResult result = provider.compileAsset(compileCtx);

        // Apply compilation result inside short optimistic-locked DB transaction
        ingestTxService.applyCompiledResultTx(event.getId(), targetNode, result, catalogNodes);
    }
}

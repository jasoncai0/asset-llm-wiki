package site.jasoncai.assetwiki.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.FreshnessStatus;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.domain.OutboxEventEntity;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.OutboxEventMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 防线 3：有界多跳 BFS 血缘级联传播与限速自愈入队服务。
 * 严格遵循后端红线：
 * 1. 每跳仅发 1 条批量 IN SQL（最多 maxHops=5 条），杜绝 N+1；
 * 2. visited 集合防图环死循环；单次传播节点上限 maxNodes=500；
 * 3. 自动重编仅在本地事务内写 Outbox 事件，带单节点冷却时间与租户配额防风暴。
 */
@Service
public class StalePropagationService {

    public static final String EVENT_RECOMPILE_STALE = "RECOMPILE_STALE";

    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetNodeMapper assetNodeMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final OutboxEventMapper outboxEventMapper;

    private final int maxHops;
    private final int maxNodes;
    private final boolean autoHealEnabled;
    private final int cooldownMinutes;
    private final int maxEnqueuePerBatch;

    public StalePropagationService(AssetWikiLinkMapper assetWikiLinkMapper,
                                   AssetNodeMapper assetNodeMapper,
                                   AssetLintIssueMapper assetLintIssueMapper,
                                   OutboxEventMapper outboxEventMapper,
                                   @Value("${asset-wiki.anti-rot.max-propagation-hops:5}") int maxHops,
                                   @Value("${asset-wiki.anti-rot.max-propagation-nodes:500}") int maxNodes,
                                   @Value("${asset-wiki.anti-rot.auto-heal.enabled:true}") boolean autoHealEnabled,
                                   @Value("${asset-wiki.anti-rot.auto-heal.cooldown-minutes:30}") int cooldownMinutes,
                                   @Value("${asset-wiki.anti-rot.auto-heal.max-enqueue-per-minute:20}") int maxEnqueuePerBatch) {
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetNodeMapper = assetNodeMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.outboxEventMapper = outboxEventMapper;
        this.maxHops = Math.max(1, Math.min(maxHops, 10));
        this.maxNodes = Math.max(10, Math.min(maxNodes, 2000));
        this.autoHealEnabled = autoHealEnabled;
        this.cooldownMinutes = Math.max(1, cooldownMinutes);
        this.maxEnqueuePerBatch = Math.max(1, maxEnqueuePerBatch);
    }

    public record PropagationOutcome(int impactedCount, int autoHealEnqueuedCount, Map<Long, Integer> hopByNodeId) {
    }

    /**
     * 在当前本地事务内执行有界多跳 BFS 传播，批量标 STALE、写带震源和跳数的工单，
     * 并对符合冷却与配额条件的有原文下游投递 RECOMPILE_STALE 自愈事件。
     */
    public PropagationOutcome propagateInTx(long tenantId,
                                            long rootCauseNodeId,
                                            String rootCauseTitle,
                                            Set<Long> seedTargetIds,
                                            String actor,
                                            boolean allowAutoHeal) {
        if (seedTargetIds == null || seedTargetIds.isEmpty()) {
            return new PropagationOutcome(0, 0, Map.of());
        }

        Set<Long> visited = new LinkedHashSet<>(seedTargetIds);
        visited.add(rootCauseNodeId);
        List<Long> frontier = new ArrayList<>(seedTargetIds);
        Map<Long, Integer> impactedHopMap = new LinkedHashMap<>();

        for (int hop = 1; hop <= maxHops && !frontier.isEmpty() && impactedHopMap.size() < maxNodes; hop++) {
            List<AssetWikiLinkEntity> incoming = assetWikiLinkMapper.selectIncomingDependencyByTargetIds(
                    tenantId, frontier, maxNodes);
            List<Long> nextFrontier = new ArrayList<>();
            for (AssetWikiLinkEntity edge : incoming) {
                Long downstreamId = edge.getSourceNodeId();
                if (downstreamId == null || visited.contains(downstreamId)) {
                    continue;
                }
                visited.add(downstreamId);
                impactedHopMap.put(downstreamId, hop);
                nextFrontier.add(downstreamId);
                if (impactedHopMap.size() >= maxNodes) {
                    break;
                }
            }
            frontier = nextFrontier;
        }

        if (impactedHopMap.isEmpty()) {
            return new PropagationOutcome(0, 0, Map.of());
        }

        List<Long> impactedIds = new ArrayList<>(impactedHopMap.keySet());
        List<AssetNodeEntity> impactedNodes = new ArrayList<>();
        for (List<Long> chunk : BatchUtils.partition(impactedIds, BatchUtils.DEFAULT_BATCH_SIZE)) {
            impactedNodes.addAll(assetNodeMapper.selectByIds(tenantId, chunk));
        }

        Map<Long, AssetNodeEntity> impactedMap = new HashMap<>(impactedNodes.size() * 2);
        List<Long> validStaleIds = new ArrayList<>();
        List<Long> noRawReviewIds = new ArrayList<>();
        List<AssetLintIssueEntity> staleIssues = new ArrayList<>();
        List<AssetNodeEntity> autoHealCandidates = new ArrayList<>();
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime cooldownCutoff = nowUtc.minusMinutes(cooldownMinutes);

        for (AssetNodeEntity dn : impactedNodes) {
            impactedMap.put(dn.getId(), dn);
            int fs = dn.getFreshnessStatus() != null ? dn.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
            if (fs == FreshnessStatus.SUPERSEDED.getCode()) {
                continue;
            }
            int hop = impactedHopMap.getOrDefault(dn.getId(), 1);
            validStaleIds.add(dn.getId());

            AssetLintIssueEntity issue = new AssetLintIssueEntity();
            issue.setTenantId(tenantId);
            issue.setPrimaryNodeId(dn.getId());
            issue.setRelatedNodeId(rootCauseNodeId);
            issue.setRootCauseNodeId(rootCauseNodeId);
            issue.setPropagationHop(hop);
            issue.setIssueType(LintIssueType.UPSTREAM_STALE.getCode());
            issue.setSeverity(hop == 1 ? 2 : 3);
            issue.setDetailMsg("上游规范《" + rootCauseTitle + "》变更（经 " + hop + " 跳传导），当前下游资产需重编译或复核");
            issue.setCreatedBy(actor);
            issue.setUpdatedBy(actor);
            staleIssues.add(issue);

            boolean hasRaw = dn.getLatestRawId() != null && dn.getLatestRawId() > 0;
            boolean isConflicted = dn.getCompileStatus() != null
                    && dn.getCompileStatus() == CompileStatus.CONFLICT_DETECTED.getCode();
            boolean inCooldown = dn.getLastAutoRecompiledAt() != null
                    && dn.getLastAutoRecompiledAt().isAfter(cooldownCutoff);

            if (!hasRaw) {
                noRawReviewIds.add(dn.getId());
            } else if (allowAutoHeal && autoHealEnabled && !isConflicted && !inCooldown) {
                autoHealCandidates.add(dn);
            }
        }

        if (!validStaleIds.isEmpty()) {
            for (List<Long> chunk : BatchUtils.partition(validStaleIds, BatchUtils.DEFAULT_BATCH_SIZE)) {
                assetNodeMapper.batchUpdateStatus(tenantId, chunk, CompileStatus.STALE.getCode(), actor);
            }
        }
        if (!noRawReviewIds.isEmpty()) {
            for (List<Long> chunk : BatchUtils.partition(noRawReviewIds, BatchUtils.DEFAULT_BATCH_SIZE)) {
                assetNodeMapper.batchUpdateFreshnessStatus(
                        tenantId, chunk, FreshnessStatus.DUE_FOR_REVIEW.getCode(), actor);
            }
        }
        for (List<AssetLintIssueEntity> chunk : BatchUtils.partition(staleIssues, BatchUtils.DEFAULT_BATCH_SIZE)) {
            assetLintIssueMapper.batchInsertIssues(chunk);
        }

        int enqueued = 0;
        if (!autoHealCandidates.isEmpty()) {
            List<Long> enqueuedNodeIds = new ArrayList<>();
            for (AssetNodeEntity candidate : autoHealCandidates) {
                if (enqueued >= maxEnqueuePerBatch) {
                    break;
                }
                OutboxEventEntity outbox = new OutboxEventEntity();
                outbox.setTenantId(tenantId);
                outbox.setEventType(EVENT_RECOMPILE_STALE);
                outbox.setAggregateId(candidate.getId());
                outbox.setPayloadRefId(candidate.getLatestRawId());
                outbox.setPreferredProvider("");
                outboxEventMapper.insertEvent(outbox);
                enqueuedNodeIds.add(candidate.getId());
                enqueued++;
            }
            if (!enqueuedNodeIds.isEmpty()) {
                assetNodeMapper.batchUpdateAutoRecompiledAt(tenantId, enqueuedNodeIds, nowUtc, actor);
            }
        }

        return new PropagationOutcome(validStaleIds.size(), enqueued, impactedHopMap);
    }
}

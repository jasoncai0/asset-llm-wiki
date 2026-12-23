package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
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
import site.jasoncai.assetwiki.domain.FreshnessPolicy;
import site.jasoncai.assetwiki.domain.LinkType;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.LlmProvider;
import site.jasoncai.assetwiki.llm.LlmProviderRouter;
import site.jasoncai.assetwiki.llm.WikiLlmModels;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeContentMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetRawSourceMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLogMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 渐进式上下文引擎：发现（L0）→ 激活（L1）→ 执行（L2）→ 产物复利回写。
 * SQL 条数与节点数量 N 无关，保持常量级，杜绝 N+1 查询。
 */
@Service
public class ProgressiveWikiService {

    private final AssetNodeMapper assetNodeMapper;
    private final AssetNodeContentMapper assetNodeContentMapper;
    private final AssetRawSourceMapper assetRawSourceMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final PermissionTreeGuard permissionTreeGuard;
    private final AclGrantCache aclGrantCache;
    private final L0CatalogCache l0CatalogCache;
    private final LlmProviderRouter llmProviderRouter;
    private final AssetIngestTxService ingestTxService;
    private final FreshnessFirewall freshnessFirewall;
    private final UsageStatBuffer usageStatBuffer;

    public ProgressiveWikiService(AssetNodeMapper assetNodeMapper,
                                  AssetNodeContentMapper assetNodeContentMapper,
                                  AssetRawSourceMapper assetRawSourceMapper,
                                  AssetWikiLinkMapper assetWikiLinkMapper,
                                  AssetLintIssueMapper assetLintIssueMapper,
                                  AssetWikiLogMapper assetWikiLogMapper,
                                  PermissionTreeGuard permissionTreeGuard,
                                  AclGrantCache aclGrantCache,
                                  L0CatalogCache l0CatalogCache,
                                  LlmProviderRouter llmProviderRouter,
                                  AssetIngestTxService ingestTxService,
                                  FreshnessFirewall freshnessFirewall,
                                  UsageStatBuffer usageStatBuffer) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetNodeContentMapper = assetNodeContentMapper;
        this.assetRawSourceMapper = assetRawSourceMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.permissionTreeGuard = permissionTreeGuard;
        this.aclGrantCache = aclGrantCache;
        this.l0CatalogCache = l0CatalogCache;
        this.llmProviderRouter = llmProviderRouter;
        this.ingestTxService = ingestTxService;
        this.freshnessFirewall = freshnessFirewall;
        this.usageStatBuffer = usageStatBuffer;
    }

    /**
     * Stage 1: Discovery (L0)
     * Uses Cache-Aside when querying first page without bypassCache.
     * On cache miss / bypassCache, executes strictly 2 SQL queries regardless of tree size.
     */
    public WikiDtos.DiscoverTreeResponse discoverTree(long afterId, int limit, boolean bypassCache) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        int boundedLimit = Math.min(Math.max(1, limit), 200);

        boolean eligibleForCache = (afterId == 0L && boundedLimit >= 100 && !bypassCache);
        boolean cacheHit = false;
        PermissionTreeGuard.GrantSnapshot grantSnapshot;
        List<AssetNodeEntity> nodes;

        if (eligibleForCache) {
            grantSnapshot = aclGrantCache.getOrLoad(
                    principal.tenantId(),
                    principal.principalKey(),
                    k -> permissionTreeGuard.loadSnapshot(principal)
            );
            String grantSig = grantSnapshot.grantSignature();
            List<AssetNodeEntity> cachedNodes = l0CatalogCache.getIfPresent(
                    principal.tenantId(), principal.principalKey(), boundedLimit, grantSig);
            if (cachedNodes != null) {
                cacheHit = true;
                nodes = cachedNodes;
            } else {
                final PermissionTreeGuard.GrantSnapshot gs = grantSnapshot;
                nodes = l0CatalogCache.getOrLoad(
                        principal.tenantId(),
                        principal.principalKey(),
                        boundedLimit,
                        grantSig,
                        k -> gs.discoverPathPrefixes().isEmpty()
                                ? List.of()
                                : List.copyOf(queryVisibleNodesFromDb(principal.tenantId(), gs, 0L, boundedLimit))
                );
            }
        } else {
            grantSnapshot = permissionTreeGuard.loadSnapshot(principal);
            nodes = grantSnapshot.discoverPathPrefixes().isEmpty()
                    ? List.of()
                    : queryVisibleNodesFromDb(principal.tenantId(), grantSnapshot, afterId, boundedLimit);
        }

        if (grantSnapshot.discoverPathPrefixes().isEmpty()) {
            return new WikiDtos.DiscoverTreeResponse(
                    principal.tenantId(), principal.principalKey(), principal.displayName(),
                    cacheHit, 0, 0L, 0, 0, 0.0, List.of());
        }

        int totalL0 = 0;
        int totalL2 = 0;
        long nextCursor = 0L;
        List<WikiDtos.L0NodeItem> items = new ArrayList<>(nodes.size());
        for (AssetNodeEntity n : nodes) {
            AssetType aType = AssetType.fromCode(n.getAssetType());
            CompileStatus cStatus = CompileStatus.fromCode(n.getCompileStatus());
            int tL0 = n.getTokenEstimateL0() != null ? n.getTokenEstimateL0() : 12;
            int tL1 = n.getTokenEstimateL1() != null ? n.getTokenEstimateL1() : 0;
            int tL2 = n.getTokenEstimateL2() != null ? n.getTokenEstimateL2() : tL0;
            totalL0 += tL0;
            totalL2 += Math.max(tL0, tL2);
            nextCursor = Math.max(nextCursor, n.getId());

            items.add(new WikiDtos.L0NodeItem(
                    n.getId(),
                    n.getParentId(),
                    n.getMaterializedPath(),
                    n.getDepth(),
                    aType.getNameCode(),
                    aType.getLabel(),
                    cStatus.getNameCode(),
                    cStatus.getLabel(),
                    n.getSlug(),
                    n.getTitle(),
                    n.getL0Summary(),
                    n.getPrimaryColorHex(),
                    tL0,
                    tL1,
                    tL2,
                    grantSnapshot.effectivePermMask(n.getMaterializedPath()),
                    n.getUpdatedAt()
            ));
        }

        double savings = totalL2 > 0 ? Math.max(0.0, (1.0 - ((double) totalL0 / totalL2)) * 100.0) : 0.0;
        return new WikiDtos.DiscoverTreeResponse(
                principal.tenantId(),
                principal.principalKey(),
                principal.displayName(),
                cacheHit,
                items.size(),
                items.size() >= boundedLimit ? nextCursor : 0L,
                totalL0,
                totalL2,
                Math.round(savings * 10.0) / 10.0,
                items
        );
    }

    /**
     * Stage 2: Activation (L1)
     * Batch-loads L1 outlines and 1-hop bidirectional edges in STRICTLY 4 SQL statements
     * regardless of whether 1 or 50 nodes are requested! Never loads MEDIUMTEXT L2 content.
     */
    public WikiDtos.ActivateNodesResponse activateNodes(List<Long> requestedNodeIds) {
        if (requestedNodeIds == null || requestedNodeIds.isEmpty() || requestedNodeIds.size() > 50) {
            throw new BizException(ErrorCode.BAD_REQUEST, "nodeIds size must be between 1 and 50");
        }
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        List<Long> distinctIds = new ArrayList<>(new LinkedHashSet<>(requestedNodeIds));

        // SQL #1：加载当前身份在租户内的全部 ACL 授权
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);

        // SQL #2：批量加载目标节点，避免逐节点查询
        List<AssetNodeEntity> nodes = assetNodeMapper.selectByIds(principal.tenantId(), distinctIds);
        if (nodes.size() != distinctIds.size()) {
            throw new BizException(ErrorCode.NOT_FOUND, "部分请求的资产节点不存在或已被归档");
        }
        for (AssetNodeEntity node : nodes) {
            grantSnapshot.requireAccess(node, PermBit.DISCOVER_L0_L1);
        }

        // SQL #3：批量只取 L1 大纲列，不读取 MEDIUMTEXT 的 L2 正文
        List<AssetNodeContentEntity> l1Contents = assetNodeContentMapper.selectL1OutlineByNodeIds(
                principal.tenantId(), distinctIds);
        Map<Long, AssetNodeContentEntity> contentMap = new HashMap<>(l1Contents.size() * 2);
        for (AssetNodeContentEntity c : l1Contents) {
            contentMap.put(c.getNodeId(), c);
        }

        // SQL #4：用 UNION 索引查询批量取 1 跳双向关系边
        List<AssetWikiLinkEntity> links = assetWikiLinkMapper.selectBidirectionalByNodeIds(
                principal.tenantId(), distinctIds, 200);

        int sumL1Tokens = 0;
        int sumAvoidedL2Tokens = 0;
        List<WikiDtos.ActivatedNodeItem> activatedItems = new ArrayList<>(nodes.size());
        for (AssetNodeEntity n : nodes) {
            AssetNodeContentEntity c = contentMap.get(n.getId());
            String outline = c != null ? c.getL1Outline() : n.getL0Summary();
            String compiler = c != null ? c.getCompilerProvider() : "none";
            int tL1 = n.getTokenEstimateL1() != null && n.getTokenEstimateL1() > 0
                    ? n.getTokenEstimateL1()
                    : BatchUtils.estimateTokens(outline);
            int tL2 = n.getTokenEstimateL2() != null ? n.getTokenEstimateL2() : tL1;
            sumL1Tokens += tL1;
            sumAvoidedL2Tokens += Math.max(0, tL2 - tL1);

            activatedItems.add(new WikiDtos.ActivatedNodeItem(
                    n.getId(),
                    n.getSlug(),
                    n.getTitle(),
                    AssetType.fromCode(n.getAssetType()).getNameCode(),
                    CompileStatus.fromCode(n.getCompileStatus()).getNameCode(),
                    n.getPrimaryColorHex(),
                    n.getL0Summary(),
                    outline,
                    compiler,
                    tL1,
                    tL2,
                    n.getUpdatedAt()
            ));
        }

        List<WikiDtos.EdgeView> edgeViews = links.stream()
                .map(ProgressiveWikiService::toEdgeView)
                .toList();

        usageStatBuffer.recordHits(principal.tenantId(), distinctIds);

        return new WikiDtos.ActivateNodesResponse(
                activatedItems.size(),
                sumL1Tokens,
                sumAvoidedL2Tokens,
                activatedItems,
                edgeViews
        );
    }

    /**
     * Stage 3: Execution (L2 & Optional Immutable Raw Source Drill-down)
     * Verifies READ_L2_RAW permission bit before returning full compiled markdown / raw source.
     */
    public WikiDtos.ExecuteNodeResponse executeReadNode(long nodeId, boolean includeRaw) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);

        AssetNodeEntity node = assetNodeMapper.selectById(principal.tenantId(), nodeId);
        grantSnapshot.requireAccess(node, PermBit.READ_L2_RAW);

        AssetNodeContentEntity content = assetNodeContentMapper.selectFullByNodeId(principal.tenantId(), nodeId);
        List<AssetWikiLinkEntity> links = assetWikiLinkMapper.selectBidirectionalByNodeIds(
                principal.tenantId(), List.of(nodeId), 100);

        String rawName = "";
        String rawText = "";
        if (includeRaw && node.getLatestRawId() != null && node.getLatestRawId() > 0) {
            AssetRawSourceEntity raw = assetRawSourceMapper.selectById(principal.tenantId(), node.getLatestRawId());
            if (raw != null) {
                rawName = raw.getSourceName();
                rawText = raw.getRawText();
            }
        }

        usageStatBuffer.recordHit(principal.tenantId(), nodeId);

        return new WikiDtos.ExecuteNodeResponse(
                node.getId(),
                node.getParentId(),
                node.getMaterializedPath(),
                node.getSlug(),
                node.getTitle(),
                AssetType.fromCode(node.getAssetType()).getNameCode(),
                CompileStatus.fromCode(node.getCompileStatus()).getNameCode(),
                node.getPrimaryColorHex(),
                node.getL0Summary(),
                content != null ? content.getL1Outline() : node.getL0Summary(),
                content != null ? content.getL2CompiledMd() : node.getL0Summary(),
                content != null ? content.getCompilerProvider() : "uncompiled",
                node.getVersion(),
                node.getTokenEstimateL2(),
                rawName,
                rawText,
                links.stream().map(ProgressiveWikiService::toEdgeView).toList(),
                node.getUpdatedAt()
        );
    }

    /**
     * Full Progressive Agent Loop:
     * L0 Discovery -> Score & Select -> L1 Batch Activation -> Selective L2 Drill-down within Token Budget ->
     * Out-of-Tx LLM Synthesis -> Optional Compounding Artifact Writeback.
     */
    public WikiDtos.ProgressiveQueryResponse progressiveQuery(WikiDtos.ProgressiveQueryRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        PermissionTreeGuard.GrantSnapshot grantSnapshot = permissionTreeGuard.loadSnapshot(principal);

        FreshnessPolicy policy = FreshnessPolicy.parseOrDefault(req.freshnessPolicy(), FreshnessPolicy.WARN_STALE);

        // Keyset 分页流式扫描所有可见节点（消除 200 节点硬截断盲区），内存仅保留 Top-5 最小堆 O(K)
        final int scanPageSize = 500;
        long cursor = 0L;
        int totalVisibleNonSpace = 0;
        int fullCorpusL2Tokens = 0;
        int discoveryL0Tokens = 0;
        PriorityQueue<ScoredNode> topHeap = new PriorityQueue<>(Comparator.comparingInt(ScoredNode::score));

        while (true) {
            List<AssetNodeEntity> page = queryVisibleNodesFromDb(principal.tenantId(), grantSnapshot, cursor, scanPageSize);
            if (page.isEmpty()) {
                break;
            }
            for (AssetNodeEntity n : page) {
                if (n.getAssetType() == AssetType.SPACE.getCode() || !freshnessFirewall.isAllowed(n, policy)) {
                    continue;
                }
                totalVisibleNonSpace++;
                discoveryL0Tokens += (n.getTokenEstimateL0() != null ? n.getTokenEstimateL0() : 15);
                fullCorpusL2Tokens += Math.max(40, n.getTokenEstimateL2() != null ? n.getTokenEstimateL2() : 120);
                int s = (int) Math.round(scoreRelevance(req.question(), n) * freshnessFirewall.scoreMultiplier(n));
                if (topHeap.size() < 5) {
                    topHeap.offer(new ScoredNode(n, s));
                } else if (s > topHeap.peek().score()) {
                    topHeap.poll();
                    topHeap.offer(new ScoredNode(n, s));
                }
            }
            cursor = page.get(page.size() - 1).getId();
            if (page.size() < scanPageSize || totalVisibleNonSpace >= 5000) {
                break;
            }
        }

        if (totalVisibleNonSpace == 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "当前角色可见空间内暂无可用知识资产");
        }

        List<ScoredNode> ranked = new ArrayList<>(topHeap);
        ranked.sort(Comparator.comparingInt(ScoredNode::score).reversed());

        // 最多取 5 个候选进入 L1 激活预算
        List<Long> l1TargetIds = ranked.stream()
                .limit(5)
                .map(sn -> sn.node().getId())
                .toList();

        // 批量加载 L1 大纲与双向边：固定 2 条 SQL，不随节点数增长
        Map<Long, AssetNodeContentEntity> l1Map = new HashMap<>();
        for (AssetNodeContentEntity c : assetNodeContentMapper.selectL1OutlineByNodeIds(principal.tenantId(), l1TargetIds)) {
            l1Map.put(c.getNodeId(), c);
        }
        List<AssetWikiLinkEntity> relatedLinks = assetWikiLinkMapper.selectBidirectionalByNodeIds(
                principal.tenantId(), l1TargetIds, 100);

        // 读取租户开放 Lint 告警（固定 1 条 SQL），把冲突与陈旧状态暴露给 Agent
        List<AssetLintIssueEntity> openIssues = assetLintIssueMapper.selectOpenIssuesKeyset(principal.tenantId(), 0L, 50);
        Set<Long> selectedIdSet = new LinkedHashSet<>(l1TargetIds);
        List<String> governanceAlerts = new ArrayList<>();
        for (AssetLintIssueEntity issue : openIssues) {
            if (selectedIdSet.contains(issue.getPrimaryNodeId()) || selectedIdSet.contains(issue.getRelatedNodeId())) {
                governanceAlerts.add(issue.getDetailMsg());
            }
        }
        // 额外汇总 1 跳内的 CONTRADICTS 边说明
        for (AssetWikiLinkEntity link : relatedLinks) {
            if (link.getLinkType() == LinkType.CONTRADICTS.getCode() && !link.getRelationNote().isBlank()) {
                String note = "图谱冲突边告警：" + link.getRelationNote();
                if (!governanceAlerts.contains(note)) {
                    governanceAlerts.add(note);
                }
            }
        }

        // 渐进式 Token 预算分配：
        // Step A：先在内存中决定需要下钻 L2 的节点，避免在循环里查库
        int plannedBudget = req.tokenBudget();
        List<Long> l2DrillIds = new ArrayList<>(2);
        for (int i = 0; i < ranked.size() && i < 5; i++) {
            AssetNodeEntity n = ranked.get(i).node();
            boolean canReadL2 = grantSnapshot.canAccess(n, PermBit.READ_L2_RAW);
            int estL2 = Math.max(30, n.getTokenEstimateL2() != null ? n.getTokenEstimateL2() : 120);
            if (i < 2 && canReadL2 && plannedBudget >= estL2 + 80) {
                l2DrillIds.add(n.getId());
                plannedBudget -= estL2;
            }
        }

        // Step B：循环外一次 IN 批量查询 L2 完整 Markdown（固定 SQL 数）
        Map<Long, AssetNodeContentEntity> l2Map = new HashMap<>();
        if (!l2DrillIds.isEmpty()) {
            for (AssetNodeContentEntity fc : assetNodeContentMapper.selectFullByNodeIds(principal.tenantId(), l2DrillIds)) {
                l2Map.put(fc.getNodeId(), fc);
            }
        }

        int remainingBudget = req.tokenBudget();
        List<WikiLlmModels.ProgressiveContextSlice> slices = new ArrayList<>();
        List<WikiDtos.LoadedNodeTrace> traces = new ArrayList<>();

        int activatedL1Count = 0;
        int activatedL1Tokens = 0;
        int executedL2Count = 0;
        int executedL2Tokens = 0;

        for (int i = 0; i < ranked.size() && i < 5; i++) {
            AssetNodeEntity n = ranked.get(i).node();
            int estL1 = Math.max(15, n.getTokenEstimateL1() != null ? n.getTokenEstimateL1() : 45);

            if (l2Map.containsKey(n.getId())) {
                AssetNodeContentEntity fullContent = l2Map.get(n.getId());
                String body = fullContent != null ? fullContent.getL2CompiledMd() : n.getL0Summary();
                int actualTokens = BatchUtils.estimateTokens(body);
                if (remainingBudget >= actualTokens) {
                    remainingBudget -= actualTokens;
                    executedL2Count++;
                    executedL2Tokens += actualTokens;

                    slices.add(new WikiLlmModels.ProgressiveContextSlice(
                            n.getId(), n.getSlug(), n.getTitle(),
                            AssetType.fromCode(n.getAssetType()).getNameCode(),
                            CompileStatus.fromCode(n.getCompileStatus()).getNameCode(),
                            "L2", body, actualTokens
                    ));
                    traces.add(new WikiDtos.LoadedNodeTrace(
                            n.getId(), n.getSlug(), n.getTitle(), "L2 (完整编译页)",
                            CompileStatus.fromCode(n.getCompileStatus()).getNameCode(), actualTokens
                    ));
                    continue;
                }
            }
            if (remainingBudget >= estL1) {
                AssetNodeContentEntity l1Entity = l1Map.get(n.getId());
                String outline = l1Entity != null ? l1Entity.getL1Outline() : n.getL0Summary();
                int actualTokens = BatchUtils.estimateTokens(outline);
                if (remainingBudget >= actualTokens) {
                    remainingBudget -= actualTokens;
                    activatedL1Count++;
                    activatedL1Tokens += actualTokens;

                    slices.add(new WikiLlmModels.ProgressiveContextSlice(
                            n.getId(), n.getSlug(), n.getTitle(),
                            AssetType.fromCode(n.getAssetType()).getNameCode(),
                            CompileStatus.fromCode(n.getCompileStatus()).getNameCode(),
                            "L1", outline, actualTokens
                    ));
                    traces.add(new WikiDtos.LoadedNodeTrace(
                            n.getId(), n.getSlug(), n.getTitle(), "L1 (结构化要点)",
                            CompileStatus.fromCode(n.getCompileStatus()).getNameCode(), actualTokens
                    ));
                }
            }
        }

        // LLM 调用放在数据库事务之外，避免长事务占用连接
        LlmProvider provider = llmProviderRouter.resolve(req.preferredProvider());
        WikiLlmModels.WikiQueryAnswer answer = provider.answerWithContext(
                new WikiLlmModels.WikiQueryPrompt(req.question(), req.tokenBudget(), slices, governanceAlerts)
        );

        Long committedId = null;
        String committedSlug = null;
        if (req.commitAsArtifact()) {
            long parentId = (req.artifactParentId() != null && req.artifactParentId() >= 0)
                    ? req.artifactParentId()
                    : ranked.getFirst().node().getParentId();
            String idemKey = (req.idempotencyKey() != null && !req.idempotencyKey().isBlank())
                    ? req.idempotencyKey()
                    : "query-artifact-" + System.currentTimeMillis();
            WikiDtos.CommitArtifactResponse committed = ingestTxService.commitArtifactTx(
                    new WikiDtos.CommitArtifactRequest(
                            parentId,
                            answer.suggestedArtifactTitle(),
                            answer.answerMarkdown(),
                            answer.citedSlugs(),
                            idemKey
                    )
            );
            committedId = committed.artifactNodeId();
            committedSlug = committed.slug();
        }

        int totalInjected = activatedL1Tokens + executedL2Tokens;
        double savedPct = fullCorpusL2Tokens > 0
                ? Math.max(0.0, (1.0 - ((double) totalInjected / fullCorpusL2Tokens)) * 100.0)
                : 0.0;

        WikiDtos.ContextBudgetBreakdown breakdown = new WikiDtos.ContextBudgetBreakdown(
                totalVisibleNonSpace,
                fullCorpusL2Tokens,
                discoveryL0Tokens,
                activatedL1Count,
                activatedL1Tokens,
                executedL2Count,
                executedL2Tokens,
                totalInjected,
                Math.round(savedPct * 10.0) / 10.0
        );

        return new WikiDtos.ProgressiveQueryResponse(
                answer.providerUsed(),
                answer.promptCacheHitTokens(),
                answer.answerMarkdown(),
                answer.citedSlugs(),
                governanceAlerts,
                breakdown,
                traces,
                committedId,
                committedSlug
        );
    }

    public List<WikiDtos.WikiLogView> listRecentLogs(int limit) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        int bounded = Math.min(Math.max(1, limit), 100);
        List<AssetWikiLogEntity> logs = assetWikiLogMapper.selectRecentLogs(principal.tenantId(), bounded);
        return logs.stream()
                .map(l -> new WikiDtos.WikiLogView(
                        l.getId(),
                        l.getNodeId(),
                        mapActionName(l.getActionType()),
                        l.getActor(),
                        l.getSummary(),
                        l.getCreatedAt()
                ))
                .toList();
    }

    private List<AssetNodeEntity> queryVisibleNodesFromDb(long tenantId,
                                                          PermissionTreeGuard.GrantSnapshot grantSnapshot,
                                                          long afterId,
                                                          int limit) {
        if (grantSnapshot.discoverPathPrefixes().isEmpty()) {
            return List.of();
        }
        if (grantSnapshot.fullTenantDiscover()) {
            return assetNodeMapper.selectTenantCatalogKeyset(tenantId, afterId, limit);
        }
        return assetNodeMapper.selectSubtreesCatalogKeyset(
                tenantId, grantSnapshot.discoverPathPrefixes(), afterId, limit);
    }

    private record ScoredNode(AssetNodeEntity node, int score) {
    }

    private static int scoreRelevance(String question, AssetNodeEntity node) {
        int score = 10;
        String q = question.toLowerCase();
        String title = node.getTitle() != null ? node.getTitle().toLowerCase() : "";
        String summary = node.getL0Summary() != null ? node.getL0Summary().toLowerCase() : "";
        String slug = node.getSlug() != null ? node.getSlug().toLowerCase() : "";

        // 优先已编译且较新的节点，同时保留冲突节点，避免告警被截断遗漏
        if (node.getCompileStatus() == CompileStatus.ACTIVE_VERIFIED.getCode()) {
            score += 15;
        } else if (node.getCompileStatus() == CompileStatus.CONFLICT_DETECTED.getCode()) {
            score += 18;
        }

        if (node.getAssetType() == AssetType.BRAND_SPEC.getCode()) {
            score += 12;
        } else if (node.getAssetType() == AssetType.CHARACTER.getCode()) {
            score += 10;
        }

        // 使用中文二元组和 ASCII 单词做轻量 L0 相关性打分
        for (String token : slug.split("[-_]")) {
            if (token.length() >= 2 && q.contains(token)) {
                score += 25;
            }
        }
        for (int i = 0; i < q.length() - 1; i++) {
            String bigram = q.substring(i, i + 2).trim();
            if (bigram.length() == 2) {
                if (title.contains(bigram)) {
                    score += 14;
                }
                if (summary.contains(bigram)) {
                    score += 6;
                }
            }
        }
        return score;
    }

    private static WikiDtos.EdgeView toEdgeView(AssetWikiLinkEntity e) {
        LinkType lt = LinkType.fromCode(e.getLinkType());
        return new WikiDtos.EdgeView(
                e.getId(),
                e.getSourceNodeId(),
                e.getTargetNodeId(),
                lt.getNameCode(),
                lt.getLabel(),
                e.getRelationNote(),
                e.getCreatedBy() != null ? e.getCreatedBy() : ""
        );
    }

    private static String mapActionName(Integer code) {
        if (code == null) {
            return "UNKNOWN";
        }
        return switch (code) {
            case 1 -> "INGEST_RAW";
            case 2 -> "COMPILE_WIKI";
            case 3 -> "COMMIT_ARTIFACT";
            case 4 -> "LINT_SCAN";
            case 5 -> "RESOLVE_ISSUE";
            case 6 -> "CREATE_LINK";
            case 7 -> "RESOLVE_CONFLICT";
            default -> "EVENT";
        };
    }
}

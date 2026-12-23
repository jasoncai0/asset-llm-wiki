package site.jasoncai.assetwiki.controller;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.ApiResponse;
import site.jasoncai.assetwiki.common.SqlCountHolder;
import site.jasoncai.assetwiki.dto.AgentConsistencyDtos;
import site.jasoncai.assetwiki.dto.AntiRotDtos;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.LlmProviderRouter;
import site.jasoncai.assetwiki.service.AgentConsistencyDemoService;
import site.jasoncai.assetwiki.service.AssetConflictService;
import site.jasoncai.assetwiki.service.AssetIdentifyService;
import site.jasoncai.assetwiki.service.AssetIngestTxService;
import site.jasoncai.assetwiki.service.AssetSearchService;
import site.jasoncai.assetwiki.service.BrandAnchorService;
import site.jasoncai.assetwiki.service.KnowledgeRotPatrolService;
import site.jasoncai.assetwiki.service.NodeLifecycleService;
import site.jasoncai.assetwiki.service.OutboxCompileService;
import site.jasoncai.assetwiki.service.ProgressiveWikiService;
import site.jasoncai.assetwiki.service.WikiLinkService;
import site.jasoncai.assetwiki.service.WikiLintService;

import java.util.List;
import java.util.Map;

/**
 * 资产 Wiki REST API：覆盖渐进式上下文读取（L0/L1/L2）、原始资料摄入、产物回写、
 * 关系与陈旧 Lint 治理、资产冲突消解以及 SQL 观测；权限与事务边界都下沉到 service 层。
 */
@RestController
@RequestMapping("/api/v1/wiki")
public class AssetWikiController {

    private final ProgressiveWikiService progressiveWikiService;
    private final OutboxCompileService outboxCompileService;
    private final AssetIngestTxService assetIngestTxService;
    private final WikiLintService wikiLintService;
    private final LlmProviderRouter llmProviderRouter;
    private final WikiLinkService wikiLinkService;
    private final AssetConflictService assetConflictService;
    private final AgentConsistencyDemoService agentConsistencyDemoService;
    private final BrandAnchorService brandAnchorService;
    private final AssetIdentifyService assetIdentifyService;
    private final AssetSearchService assetSearchService;
    private final NodeLifecycleService nodeLifecycleService;
    private final KnowledgeRotPatrolService knowledgeRotPatrolService;

    public AssetWikiController(ProgressiveWikiService progressiveWikiService,
                               OutboxCompileService outboxCompileService,
                               AssetIngestTxService assetIngestTxService,
                               WikiLintService wikiLintService,
                               LlmProviderRouter llmProviderRouter,
                               WikiLinkService wikiLinkService,
                               AssetConflictService assetConflictService,
                               AgentConsistencyDemoService agentConsistencyDemoService,
                               BrandAnchorService brandAnchorService,
                               AssetIdentifyService assetIdentifyService,
                               AssetSearchService assetSearchService,
                               NodeLifecycleService nodeLifecycleService,
                               KnowledgeRotPatrolService knowledgeRotPatrolService) {
        this.progressiveWikiService = progressiveWikiService;
        this.outboxCompileService = outboxCompileService;
        this.assetIngestTxService = assetIngestTxService;
        this.wikiLintService = wikiLintService;
        this.llmProviderRouter = llmProviderRouter;
        this.wikiLinkService = wikiLinkService;
        this.assetConflictService = assetConflictService;
        this.agentConsistencyDemoService = agentConsistencyDemoService;
        this.brandAnchorService = brandAnchorService;
        this.assetIdentifyService = assetIdentifyService;
        this.assetSearchService = assetSearchService;
        this.nodeLifecycleService = nodeLifecycleService;
        this.knowledgeRotPatrolService = knowledgeRotPatrolService;
    }

    @GetMapping("/brands")
    public ApiResponse<List<BrandDtos.BrandView>> listBrands() {
        return ApiResponse.ok(brandAnchorService.list(PrincipalContext.required()));
    }

    @PostMapping("/brands")
    public ApiResponse<BrandDtos.BrandView> registerBrand(
            @Valid @RequestBody BrandDtos.RegisterBrandRequest req) {
        return ApiResponse.ok(brandAnchorService.register(PrincipalContext.required(), req));
    }

    @PostMapping("/brands/{nodeId}/aliases")
    public ApiResponse<BrandDtos.BrandView> addBrandAlias(
            @PathVariable("nodeId") long nodeId,
            @Valid @RequestBody BrandDtos.AddAliasRequest req) {
        return ApiResponse.ok(brandAnchorService.addAlias(PrincipalContext.required(), nodeId, req));
    }

    @PostMapping("/brands/identify")
    public ApiResponse<BrandDtos.IdentifyResponse> identifyBrand(
            @Valid @RequestBody BrandDtos.IdentifyRequest req) {
        return ApiResponse.ok(assetIdentifyService.identify(PrincipalContext.required(), req));
    }

    @PostMapping("/assets/search")
    public ApiResponse<BrandDtos.SearchResponse> searchAssets(
            @Valid @RequestBody BrandDtos.SearchAssetsRequest req) {
        return ApiResponse.ok(assetSearchService.search(PrincipalContext.required(), req));
    }

    @GetMapping("/principals")
    public ApiResponse<Map<String, Object>> listPrincipals() {
        return ApiResponse.ok(Map.of(
                "current", PrincipalContext.required(),
                "presets", PrincipalContext.listPresets()
        ));
    }

    @GetMapping("/providers")
    public ApiResponse<Map<String, Object>> getProviders() {
        return ApiResponse.ok(llmProviderRouter.getProviderStatus());
    }

    @PostMapping("/providers")
    public ApiResponse<Map<String, Object>> updateProviders(@RequestBody WikiDtos.ProviderUpdateRequest req) {
        llmProviderRouter.updateProviderSettings(req.defaultProvider(), req.baseUrl(), req.apiKey(), req.model());
        return ApiResponse.ok(llmProviderRouter.getProviderStatus());
    }

    // 发现层（L0）：按 id keyset 分页返回可见节点摘要，不加载 L1/L2 正文
    @GetMapping("/discover")
    public ApiResponse<WikiDtos.DiscoverTreeResponse> discover(
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "false") boolean bypassCache) {
        return ApiResponse.ok(progressiveWikiService.discoverTree(afterId, limit, bypassCache));
    }

    // 激活层（L1）：批量取大纲与 1 跳双向关系，单批上限 50
    @PostMapping("/activate")
    public ApiResponse<WikiDtos.ActivateNodesResponse> activate(
            @Valid @RequestBody WikiDtos.ActivateRequest req) {
        return ApiResponse.ok(progressiveWikiService.activateNodes(req.nodeIds()));
    }

    // 执行层（L2）：读取单个节点完整 Markdown，可选带原始资料
    @GetMapping("/nodes/{id}/execute")
    public ApiResponse<WikiDtos.ExecuteNodeResponse> executeRead(
            @PathVariable("id") long id,
            @RequestParam(defaultValue = "true") boolean includeRaw) {
        return ApiResponse.ok(progressiveWikiService.executeReadNode(id, includeRaw));
    }

    // 摄入原始资料并写入 outbox；compileImmediately=true 时同步触发编译
    @PostMapping("/ingest")
    public ApiResponse<WikiDtos.IngestAssetResponse> ingest(
            @Valid @RequestBody WikiDtos.IngestAssetRequest req) {
        return ApiResponse.ok(outboxCompileService.ingestAndOptionallyCompile(req));
    }

    // 手动重编该节点最新 raw；不新增 raw 版本，默认同步消费当前 pending 批次
    @PostMapping("/nodes/{id}/recompile")
    public ApiResponse<WikiDtos.RecompileNodeResponse> recompileNode(
            @PathVariable("id") long id,
            @RequestParam(defaultValue = "true") boolean compileImmediately) {
        return ApiResponse.ok(outboxCompileService.recompileNode(id, compileImmediately));
    }

    // 手动添加关系边；写权限校验落在 source，target 至少需要可发现权限
    @PostMapping("/links")
    public ApiResponse<WikiDtos.CreateLinkResponse> createLink(
            @Valid @RequestBody WikiDtos.CreateLinkRequest req) {
        return ApiResponse.ok(wikiLinkService.createLink(req));
    }

    // 手动消费一批待编译 outbox 事件，生产环境由调度任务触发
    @PostMapping("/outbox/drain")
    public ApiResponse<Map<String, Object>> drainOutbox(
            @RequestParam(defaultValue = "20") int limit) {
        int processed = outboxCompileService.drainPendingBatch(limit);
        return ApiResponse.ok(Map.of("processedCount", processed));
    }

    // 渐进式问答：自动完成 L0 筛选、L1 激活、预算内 L2 注入，可选回写产物
    @PostMapping("/query")
    public ApiResponse<WikiDtos.ProgressiveQueryResponse> query(
            @Valid @RequestBody WikiDtos.ProgressiveQueryRequest req) {
        return ApiResponse.ok(progressiveWikiService.progressiveQuery(req));
    }

    // 显式提交 Agent 产物并建立 DERIVED_FROM 关系边
    @PostMapping("/artifacts")
    public ApiResponse<WikiDtos.CommitArtifactResponse> commitArtifact(
            @Valid @RequestBody WikiDtos.CommitArtifactRequest req) {
        return ApiResponse.ok(assetIngestTxService.commitArtifactTx(req));
    }

    @GetMapping("/lint")
    public ApiResponse<WikiDtos.LintReportResponse> listLintIssues() {
        return ApiResponse.ok(wikiLintService.listOpenIssues());
    }

    // 全量扫描结构性问题（孤儿资产与断链），并重算旧的结构性告警
    @PostMapping("/lint/scan")
    public ApiResponse<WikiDtos.LintReportResponse> runLintScan() {
        return ApiResponse.ok(wikiLintService.runFullLintScan());
    }

    @PostMapping("/lint/{id}/resolve")
    public ApiResponse<Map<String, Object>> resolveLintIssue(@PathVariable("id") long id) {
        wikiLintService.resolveIssue(id);
        return ApiResponse.ok(Map.of("resolvedId", id));
    }

    // 读取指定节点的冲突对比上下文（对端冲突规范、CONTRADICTS 边、受波及下游陈旧资产）
    @GetMapping("/nodes/{id}/conflict-context")
    public ApiResponse<WikiDtos.ConflictContextResponse> getConflictContext(@PathVariable("id") long id) {
        return ApiResponse.ok(assetConflictService.getConflictContext(id));
    }

    // 执行资产解冲突策略（SUPERSEDE_PEER / KEEP_PEER_ARCHIVE_CURRENT / COEXIST_EXEMPT / EDIT_RAW_AND_RECOMPILE）
    @PostMapping("/nodes/{id}/resolve-conflict")
    public ApiResponse<WikiDtos.ResolveConflictResponse> resolveNodeConflict(
            @PathVariable("id") long id,
            @Valid @RequestBody WikiDtos.ResolveConflictRequest req) {
        return ApiResponse.ok(assetConflictService.resolveConflict(id, req));
    }

    // Agent 生成一致性强约束闭环 Demo：L0->L1->L2 提取唯一权威契约 + 冲突门禁 + 多触点生成红线断言与漂移自动纠偏
    @PostMapping("/agent-demo/consistency-run")
    public ApiResponse<AgentConsistencyDtos.ConsistencyDemoResponse> runAgentConsistencyDemo(
            @Valid @RequestBody AgentConsistencyDtos.ConsistencyDemoRequest req) {
        return ApiResponse.ok(agentConsistencyDemoService.runConsistencyDemo(req));
    }

    // --- 防知识腐化（Anti-Knowledge-Rot）生命周期与健康度大盘接口 ---
    @PostMapping("/nodes/{id}/verify")
    public ApiResponse<AntiRotDtos.NodeLifecycleView> verifyNode(
            @PathVariable("id") long id,
            @Valid @RequestBody(required = false) AntiRotDtos.VerifyNodeRequest req) {
        return ApiResponse.ok(nodeLifecycleService.verifyNode(id, req));
    }

    @PostMapping("/nodes/{id}/promote")
    public ApiResponse<AntiRotDtos.NodeLifecycleView> promoteNode(@PathVariable("id") long id) {
        return ApiResponse.ok(nodeLifecycleService.promoteArtifact(id));
    }

    @PostMapping("/nodes/{id}/lifecycle")
    public ApiResponse<AntiRotDtos.NodeLifecycleView> updateLifecycle(
            @PathVariable("id") long id,
            @Valid @RequestBody AntiRotDtos.UpdateLifecycleRequest req) {
        return ApiResponse.ok(nodeLifecycleService.updateLifecycle(id, req));
    }

    @GetMapping("/health/overview")
    public ApiResponse<AntiRotDtos.HealthOverviewResponse> getHealthOverview() {
        return ApiResponse.ok(knowledgeRotPatrolService.getHealthOverview());
    }

    @PostMapping("/health/patrol")
    public ApiResponse<AntiRotDtos.PatrolRunResponse> runAntiRotPatrol(
            @RequestParam(defaultValue = "false") boolean dryRun) {
        return ApiResponse.ok(knowledgeRotPatrolService.triggerManualPatrol(dryRun));
    }

    @PostMapping("/health/auto-heal")
    public ApiResponse<AntiRotDtos.AutoHealResponse> runAutoHeal() {
        return ApiResponse.ok(knowledgeRotPatrolService.triggerAutoHeal());
    }

    @GetMapping("/logs")
    public ApiResponse<List<WikiDtos.WikiLogView>> listLogs(
            @RequestParam(defaultValue = "30") int limit) {
        return ApiResponse.ok(progressiveWikiService.listRecentLogs(limit));
    }

    // 返回本次请求已记录的 SQL 预览（最多 50 条），用于控制台观测与排查 N+1
    @GetMapping("/sql-last")
    public ApiResponse<List<String>> currentRequestSqlPreview() {
        return ApiResponse.ok(SqlCountHolder.getQueries());
    }
}

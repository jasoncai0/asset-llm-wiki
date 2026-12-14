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
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.LlmProviderRouter;
import site.jasoncai.assetwiki.service.AssetIngestTxService;
import site.jasoncai.assetwiki.service.OutboxCompileService;
import site.jasoncai.assetwiki.service.ProgressiveWikiService;
import site.jasoncai.assetwiki.service.WikiLintService;

import java.util.List;
import java.util.Map;

/**
 * 资产 Wiki REST API：覆盖渐进式上下文读取（L0/L1/L2）、原始资料摄入、产物回写、
 * 关系与陈旧 Lint 治理以及 SQL 观测；权限与事务边界都下沉到 service 层。
 */
@RestController
@RequestMapping("/api/v1/wiki")
public class AssetWikiController {

    private final ProgressiveWikiService progressiveWikiService;
    private final OutboxCompileService outboxCompileService;
    private final AssetIngestTxService assetIngestTxService;
    private final WikiLintService wikiLintService;
    private final LlmProviderRouter llmProviderRouter;

    public AssetWikiController(ProgressiveWikiService progressiveWikiService,
                               OutboxCompileService outboxCompileService,
                               AssetIngestTxService assetIngestTxService,
                               WikiLintService wikiLintService,
                               LlmProviderRouter llmProviderRouter) {
        this.progressiveWikiService = progressiveWikiService;
        this.outboxCompileService = outboxCompileService;
        this.assetIngestTxService = assetIngestTxService;
        this.wikiLintService = wikiLintService;
        this.llmProviderRouter = llmProviderRouter;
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

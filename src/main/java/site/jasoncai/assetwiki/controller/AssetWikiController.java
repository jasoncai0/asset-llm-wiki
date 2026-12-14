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

    @GetMapping("/discover")
    public ApiResponse<WikiDtos.DiscoverTreeResponse> discover(
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "false") boolean bypassCache) {
        return ApiResponse.ok(progressiveWikiService.discoverTree(afterId, limit, bypassCache));
    }

    @PostMapping("/activate")
    public ApiResponse<WikiDtos.ActivateNodesResponse> activate(
            @Valid @RequestBody WikiDtos.ActivateRequest req) {
        return ApiResponse.ok(progressiveWikiService.activateNodes(req.nodeIds()));
    }

    @GetMapping("/nodes/{id}/execute")
    public ApiResponse<WikiDtos.ExecuteNodeResponse> executeRead(
            @PathVariable("id") long id,
            @RequestParam(defaultValue = "true") boolean includeRaw) {
        return ApiResponse.ok(progressiveWikiService.executeReadNode(id, includeRaw));
    }

    @PostMapping("/ingest")
    public ApiResponse<WikiDtos.IngestAssetResponse> ingest(
            @Valid @RequestBody WikiDtos.IngestAssetRequest req) {
        return ApiResponse.ok(outboxCompileService.ingestAndOptionallyCompile(req));
    }

    @PostMapping("/outbox/drain")
    public ApiResponse<Map<String, Object>> drainOutbox(
            @RequestParam(defaultValue = "20") int limit) {
        int processed = outboxCompileService.drainPendingBatch(limit);
        return ApiResponse.ok(Map.of("processedCount", processed));
    }

    @PostMapping("/query")
    public ApiResponse<WikiDtos.ProgressiveQueryResponse> query(
            @Valid @RequestBody WikiDtos.ProgressiveQueryRequest req) {
        return ApiResponse.ok(progressiveWikiService.progressiveQuery(req));
    }

    @PostMapping("/artifacts")
    public ApiResponse<WikiDtos.CommitArtifactResponse> commitArtifact(
            @Valid @RequestBody WikiDtos.CommitArtifactRequest req) {
        return ApiResponse.ok(assetIngestTxService.commitArtifactTx(req));
    }

    @GetMapping("/lint")
    public ApiResponse<WikiDtos.LintReportResponse> listLintIssues() {
        return ApiResponse.ok(wikiLintService.listOpenIssues());
    }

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

    @GetMapping("/sql-last")
    public ApiResponse<List<String>> currentRequestSqlPreview() {
        return ApiResponse.ok(SqlCountHolder.getQueries());
    }
}

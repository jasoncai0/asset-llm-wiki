package site.jasoncai.assetwiki.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import site.jasoncai.assetwiki.common.SqlCountHolder;
import site.jasoncai.assetwiki.dto.AgentConsistencyDtos;
import site.jasoncai.assetwiki.dto.AntiRotDtos;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.service.AgentConsistencyDemoService;
import site.jasoncai.assetwiki.service.AssetIdentifyService;
import site.jasoncai.assetwiki.service.AssetSearchService;
import site.jasoncai.assetwiki.service.AssetConflictService;
import site.jasoncai.assetwiki.service.KnowledgeRotPatrolService;
import site.jasoncai.assetwiki.service.NodeLifecycleService;
import site.jasoncai.assetwiki.service.OutboxCompileService;
import site.jasoncai.assetwiki.service.ProgressiveWikiService;
import site.jasoncai.assetwiki.service.WikiLintService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP（Model Context Protocol）JSON-RPC 2.0 端点（/mcp）。
 * 把 AssetWiki OS 的查询、摄入、解冲突和治理能力暴露为标准 MCP 工具，并复用三层权限校验。
 */
@RestController
@RequestMapping("/mcp")
public class McpJsonRpcController {

    private final ObjectMapper objectMapper;
    private final ProgressiveWikiService progressiveWikiService;
    private final OutboxCompileService outboxCompileService;
    private final WikiLintService wikiLintService;
    private final AssetConflictService assetConflictService;
    private final AgentConsistencyDemoService agentConsistencyDemoService;
    private final AssetIdentifyService assetIdentifyService;
    private final AssetSearchService assetSearchService;
    private final NodeLifecycleService nodeLifecycleService;
    private final KnowledgeRotPatrolService knowledgeRotPatrolService;

    public McpJsonRpcController(ObjectMapper objectMapper,
                                ProgressiveWikiService progressiveWikiService,
                                OutboxCompileService outboxCompileService,
                                WikiLintService wikiLintService,
                                AssetConflictService assetConflictService,
                                AgentConsistencyDemoService agentConsistencyDemoService,
                                AssetIdentifyService assetIdentifyService,
                                AssetSearchService assetSearchService,
                                NodeLifecycleService nodeLifecycleService,
                                KnowledgeRotPatrolService knowledgeRotPatrolService) {
        this.objectMapper = objectMapper;
        this.progressiveWikiService = progressiveWikiService;
        this.outboxCompileService = outboxCompileService;
        this.wikiLintService = wikiLintService;
        this.assetConflictService = assetConflictService;
        this.agentConsistencyDemoService = agentConsistencyDemoService;
        this.assetIdentifyService = assetIdentifyService;
        this.assetSearchService = assetSearchService;
        this.nodeLifecycleService = nodeLifecycleService;
        this.knowledgeRotPatrolService = knowledgeRotPatrolService;
    }

    @PostMapping
    public Map<String, Object> handleJsonRpc(@RequestBody JsonNode request) {
        Object id = request.has("id") ? objectMapper.convertValue(request.get("id"), Object.class) : 1;
        String method = request.path("method").asText("");
        JsonNode params = request.path("params");

        try {
            Object result = switch (method) {
                case "initialize" -> Map.of(
                        "protocolVersion", "2025-03-26",
                        "serverInfo", Map.of("name", "asset-llm-wiki-mcp", "version", "0.1.0"),
                        "capabilities", Map.of("tools", Map.of("listChanged", false))
                );
                case "tools/list" -> Map.of("tools", buildToolDefinitions());
                case "tools/call" -> executeToolCall(params);
                default -> throw new IllegalArgumentException("Unsupported MCP JSON-RPC method: " + method);
            };

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("jsonrpc", "2.0");
            resp.put("id", id);
            resp.put("result", result);
            resp.put("_telemetry", Map.of("sqlCount", SqlCountHolder.getCount()));
            return resp;
        } catch (Exception ex) {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("jsonrpc", "2.0");
            resp.put("id", id);
            resp.put("error", Map.of(
                    "code", -32000,
                    "message", ex.getMessage() != null ? ex.getMessage() : "Tool execution failed"
            ));
            resp.put("_telemetry", Map.of("sqlCount", SqlCountHolder.getCount()));
            return resp;
        }
    }

    private Map<String, Object> executeToolCall(JsonNode params) throws Exception {
        String toolName = params.path("name").asText("");
        JsonNode args = params.path("arguments");

        Object payload = switch (toolName) {
            case "wiki_discover_tree" -> progressiveWikiService.discoverTree(
                    args.path("afterId").asLong(0L),
                    args.path("limit").asInt(100),
                    args.path("bypassCache").asBoolean(false)
            );
            case "wiki_activate_nodes" -> {
                List<Long> ids = new ArrayList<>();
                for (JsonNode n : args.path("nodeIds")) {
                    ids.add(n.asLong());
                }
                yield progressiveWikiService.activateNodes(ids);
            }
            case "wiki_execute_read" -> progressiveWikiService.executeReadNode(
                    args.path("nodeId").asLong(),
                    args.path("includeRaw").asBoolean(true)
            );
            case "wiki_ingest_raw" -> outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            args.path("parentId").asLong(0L),
                            args.path("slug").asText(),
                            args.path("title").asText(),
                            args.path("assetType").asInt(6),
                            args.path("sourceName").asText("mcp-ingest.md"),
                            args.path("rawText").asText(),
                            args.path("idempotencyKey").asText("mcp-" + System.currentTimeMillis()),
                            args.path("preferredProvider").asText(""),
                            args.path("compileImmediately").asBoolean(true)
                    )
            );
            case "wiki_progressive_query" -> progressiveWikiService.progressiveQuery(
                    new WikiDtos.ProgressiveQueryRequest(
                            args.path("question").asText(),
                            args.path("tokenBudget").asInt(1600),
                            args.path("preferredProvider").asText(""),
                            args.path("commitAsArtifact").asBoolean(false),
                            args.has("artifactParentId") ? args.path("artifactParentId").asLong() : null,
                            args.path("idempotencyKey").asText(""),
                            args.has("freshnessPolicy") ? args.path("freshnessPolicy").asText() : null
                    )
            );
            case "wiki_run_lint" -> wikiLintService.runFullLintScan();
            case "wiki_resolve_conflict" -> assetConflictService.resolveConflict(
                    args.path("nodeId").asLong(),
                    new WikiDtos.ResolveConflictRequest(
                            args.path("strategy").asText("SUPERSEDE_PEER"),
                            args.has("peerNodeId") ? args.path("peerNodeId").asLong() : null,
                            args.has("expectedVersion") ? args.path("expectedVersion").asInt() : null,
                            args.path("healDownstreamStale").asBoolean(true),
                            args.path("resolutionNote").asText(""),
                            args.path("updatedRawText").asText("")
                    )
            );
            case "wiki_agent_consistency_run" -> {
                List<String> channels = new ArrayList<>();
                if (args.has("channels") && args.path("channels").isArray()) {
                    for (JsonNode c : args.path("channels")) {
                        if (c.isTextual() && !c.asText().isBlank()) {
                            channels.add(c.asText().trim());
                        }
                    }
                }
                yield agentConsistencyDemoService.runConsistencyDemo(
                        new AgentConsistencyDtos.ConsistencyDemoRequest(
                                args.path("campaignTheme").asText("2026夏季星河气泡水全渠道联名宣发"),
                                channels.isEmpty() ? null : channels,
                                args.path("strictConflictGate").asBoolean(true),
                                args.path("simulateDriftAndAutoRepair").asBoolean(true),
                                args.path("includeUnconstrainedBaseline").asBoolean(true),
                                args.path("commitPassedArtifacts").asBoolean(false),
                                args.path("preferredProvider").asText("")
                        )
                );
            }
            case "wiki_identify_asset" -> assetIdentifyService.identify(
                    site.jasoncai.assetwiki.auth.PrincipalContext.required(),
                    new BrandDtos.IdentifyRequest(
                            args.path("query").asText(),
                            args.path("hintAssetType").asText(""),
                            args.path("scope").asText(""),
                            args.has("topK") ? args.path("topK").asInt() : null
                    )
            );
            case "wiki_search_assets" -> assetSearchService.search(
                    site.jasoncai.assetwiki.auth.PrincipalContext.required(),
                    new BrandDtos.SearchAssetsRequest(
                            args.path("query").asText(),
                            args.path("scope").asText(),
                            args.has("tokenBudget") ? args.path("tokenBudget").asInt() : null,
                            args.has("limit") ? args.path("limit").asInt() : null,
                            args.has("includeL1") ? args.path("includeL1").asBoolean() : null,
                            args.has("freshnessPolicy") ? args.path("freshnessPolicy").asText() : null
                    )
            );
            case "wiki_health_overview" -> knowledgeRotPatrolService.getHealthOverview();
            case "wiki_verify_node" -> nodeLifecycleService.verifyNode(
                    args.path("nodeId").asLong(),
                    new AntiRotDtos.VerifyNodeRequest(
                            null,
                            args.has("reviewIntervalDays") ? args.path("reviewIntervalDays").asInt() : null,
                            args.has("expectedVersion") ? args.path("expectedVersion").asInt() : null,
                            args.path("note").asText("")
                    )
            );
            default -> throw new IllegalArgumentException("Unknown MCP tool: " + toolName);
        };

        String textJson = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload);
        return Map.of(
                "content", List.of(Map.of("type", "text", "text", textJson)),
                "isError", false
        );
    }

    private List<Map<String, Object>> buildToolDefinitions() {
        return List.of(
                Map.of(
                        "name", "wiki_discover_tree",
                        "description", "Stage 1 Discovery (L0): Browse visible asset & permission tree catalog with 1-line summaries and token estimates.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "afterId", Map.of("type", "integer", "default", 0),
                                        "limit", Map.of("type", "integer", "default", 100),
                                        "bypassCache", Map.of("type", "boolean", "default", false)
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_activate_nodes",
                        "description", "Stage 2 Activation (L1): Batch-load structured L1 key facts and bidirectional wiki graph links for selected nodeIds in O(1) SQL.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("nodeIds"),
                                "properties", Map.of(
                                        "nodeIds", Map.of("type", "array", "items", Map.of("type", "integer"))
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_execute_read",
                        "description", "Stage 3 Execution (L2): Read full compiled Wiki Markdown and immutable primary raw source for a targeted nodeId.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("nodeId"),
                                "properties", Map.of(
                                        "nodeId", Map.of("type", "integer"),
                                        "includeRaw", Map.of("type", "boolean", "default", true)
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_ingest_raw",
                        "description", "Ingest immutable raw asset source into target tree directory and trigger Outbox LLM Wiki compilation & contradiction detection.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("parentId", "slug", "title", "rawText"),
                                "properties", Map.of(
                                        "parentId", Map.of("type", "integer"),
                                        "slug", Map.of("type", "string"),
                                        "title", Map.of("type", "string"),
                                        "assetType", Map.of("type", "integer", "default", 2),
                                        "rawText", Map.of("type", "string")
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_progressive_query",
                        "description", "Execute L0->L1->L2 progressive context retrieval within tokenBudget and optionally commit synthesized output back as an AGENT_ARTIFACT.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("question"),
                                "properties", Map.of(
                                        "question", Map.of("type", "string"),
                                        "tokenBudget", Map.of("type", "integer", "default", 1600),
                                        "commitAsArtifact", Map.of("type", "boolean", "default", false)
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_run_lint",
                        "description", "Run Wiki knowledge hygiene scan to detect fact contradictions, stale downstream assets, orphan nodes, and broken links.",
                        "inputSchema", Map.of("type", "object", "properties", Map.of())
                ),
                Map.of(
                        "name", "wiki_resolve_conflict",
                        "description", "Resolve an asset conflict using SUPERSEDE_PEER, KEEP_PEER_ARCHIVE_CURRENT, COEXIST_EXEMPT, or EDIT_RAW_AND_RECOMPILE.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("nodeId", "strategy"),
                                "properties", Map.of(
                                        "nodeId", Map.of("type", "integer"),
                                        "strategy", Map.of("type", "string"),
                                        "peerNodeId", Map.of("type", "integer"),
                                        "healDownstreamStale", Map.of("type", "boolean", "default", true),
                                        "resolutionNote", Map.of("type", "string"),
                                        "updatedRawText", Map.of("type", "string")
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_agent_consistency_run",
                        "description", "Run multi-channel Agent generation with AssetWiki progressive contract extraction, pre-generation conflict gate, deterministic rule assertions, and drift auto-repair.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("campaignTheme"),
                                "properties", Map.of(
                                        "campaignTheme", Map.of("type", "string"),
                                        "channels", Map.of("type", "array", "items", Map.of("type", "string")),
                                        "strictConflictGate", Map.of("type", "boolean", "default", true),
                                        "simulateDriftAndAutoRepair", Map.of("type", "boolean", "default", true),
                                        "commitPassedArtifacts", Map.of("type", "boolean", "default", false)
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_identify_asset",
                        "description", "Resolve a brand mention into a unique brand anchor (LOCKED), return candidate brands (AMBIGUOUS), or report UNRESOLVED. Returns a short brand card and a scope URI; it does not list brand assets.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("query"),
                                "properties", Map.of(
                                        "query", Map.of("type", "string"),
                                        "hintAssetType", Map.of("type", "string"),
                                        "scope", Map.of("type", "string"),
                                        "topK", Map.of("type", "integer", "default", 3)
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_search_assets",
                        "description", "Search assets inside a mandatory scope (asset://tenant | asset://brand/{nodeId} | asset://node/{nodeId}) and return L0/L1 text packed within tokenBudget.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("query", "scope"),
                                "properties", Map.of(
                                        "query", Map.of("type", "string"),
                                        "scope", Map.of("type", "string"),
                                        "tokenBudget", Map.of("type", "integer", "default", 800),
                                        "limit", Map.of("type", "integer", "default", 5),
                                        "includeL1", Map.of("type", "boolean", "default", true),
                                        "freshnessPolicy", Map.of("type", "string", "default", "WARN_STALE")
                                )
                        )
                ),
                Map.of(
                        "name", "wiki_health_overview",
                        "description", "Get tenant knowledge health score (0-100), freshness/authority distribution, and recent anti-rot patrol snapshots.",
                        "inputSchema", Map.of("type", "object", "properties", Map.of())
                ),
                Map.of(
                        "name", "wiki_verify_node",
                        "description", "Human-authorized verification of a node to refresh last_verified_at / next_review_at and restore FRESH status.",
                        "inputSchema", Map.of(
                                "type", "object",
                                "required", List.of("nodeId"),
                                "properties", Map.of(
                                        "nodeId", Map.of("type", "integer"),
                                        "reviewIntervalDays", Map.of("type", "integer"),
                                        "note", Map.of("type", "string")
                                )
                        )
                )
        );
    }
}

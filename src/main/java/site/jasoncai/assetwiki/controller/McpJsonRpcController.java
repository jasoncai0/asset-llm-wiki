package site.jasoncai.assetwiki.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import site.jasoncai.assetwiki.common.SqlCountHolder;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.service.OutboxCompileService;
import site.jasoncai.assetwiki.service.ProgressiveWikiService;
import site.jasoncai.assetwiki.service.WikiLintService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Model Context Protocol (MCP) JSON-RPC 2.0 Server Endpoint (/mcp).
 * Exposes AssetWiki OS system calls as standardized MCP tools with 3-layer permission enforcement.
 */
@RestController
@RequestMapping("/mcp")
public class McpJsonRpcController {

    private final ObjectMapper objectMapper;
    private final ProgressiveWikiService progressiveWikiService;
    private final OutboxCompileService outboxCompileService;
    private final WikiLintService wikiLintService;

    public McpJsonRpcController(ObjectMapper objectMapper,
                                ProgressiveWikiService progressiveWikiService,
                                OutboxCompileService outboxCompileService,
                                WikiLintService wikiLintService) {
        this.objectMapper = objectMapper;
        this.progressiveWikiService = progressiveWikiService;
        this.outboxCompileService = outboxCompileService;
        this.wikiLintService = wikiLintService;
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
                            args.path("idempotencyKey").asText("")
                    )
            );
            case "wiki_run_lint" -> wikiLintService.runFullLintScan();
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
                )
        );
    }
}

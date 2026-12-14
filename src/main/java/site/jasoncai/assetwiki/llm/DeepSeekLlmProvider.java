package site.jasoncai.assetwiki.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase-1 Primary LLM Provider: DeepSeek (OpenAI-compatible Chat Completions + JSON Output + Prefix Cache Affinity).
 * Follows backend-standards.md:
 * - Explicit connect/read timeouts
 * - Bounded retry with exponential backoff + jitter
 * - SSRF host & IP validation (blocks loopback/private/link-local/cloud metadata addresses)
 * - API key never logged or persisted to DB
 */
@Component
public class DeepSeekLlmProvider implements LlmProvider {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekLlmProvider.class);
    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("#[0-9A-Fa-f]{6}");

    /**
     * Static schema.md system instruction placed at prefix position 0 to maximize DeepSeek KV Prompt Cache hits.
     */
    private static final String STATIC_WIKI_SCHEMA_PROMPT = """
            You are AssetWiki-OS Compiler & Context Reasoning Engine.
            You maintain a compounding, asset-centric enterprise knowledge tree (Brand Specs, Characters, Products, Materials, Concepts, Agent Artifacts).
            Follow these strict schema rules:
            1. Compilation-First: Extract structured facts (such as primary hex colors like #00C896, dimensions, constraints, rules) from immutable raw sources.
            2. Cross-Linking: Compare against existing catalog peers. Emit explicit edges with targetSlug and linkType in [REFERENCES, DERIVED_FROM, CONTRADICTS, SUPERSEDES].
            3. Contradiction Governance: Whenever a new source changes or conflicts with an active peer's key parameter (e.g. brand color, safety rule, spec parameter), emit a CONTRADICTS edge and explain the conflict clearly in contradictionNotes.
            4. Progressive Tiers:
               - l0Summary: <= 120 chars one-line index description.
               - l1Outline: 3-5 concise bullet points of verifiable facts and constraints.
               - l2CompiledMd: Structured Markdown wiki page using [[target-slug]] inline wikilinks and clear sections.
            Always output valid JSON matching the requested schema. Respond in Simplified Chinese.
            """;

    private record RuntimeConfig(String baseUrl, String apiKey, String model) {
    }

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final int readTimeoutMs;
    private final int maxRetries;
    private final AtomicReference<RuntimeConfig> runtimeConfig;

    public DeepSeekLlmProvider(
            ObjectMapper objectMapper,
            @Value("${asset-wiki.llm.deepseek.base-url:https://api.deepseek.com}") String baseUrl,
            @Value("${asset-wiki.llm.deepseek.api-key:}") String apiKey,
            @Value("${asset-wiki.llm.deepseek.model:deepseek-chat}") String model,
            @Value("${asset-wiki.llm.deepseek.connect-timeout-ms:4000}") int connectTimeoutMs,
            @Value("${asset-wiki.llm.deepseek.read-timeout-ms:35000}") int readTimeoutMs,
            @Value("${asset-wiki.llm.deepseek.max-retries:2}") int maxRetries) {
        this.objectMapper = objectMapper;
        this.readTimeoutMs = readTimeoutMs;
        this.maxRetries = Math.min(Math.max(maxRetries, 0), 3);
        validateSafeExternalUrl(baseUrl);
        this.runtimeConfig = new AtomicReference<>(new RuntimeConfig(trimSlash(baseUrl), apiKey != null ? apiKey.trim() : "", model));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(1000, connectTimeoutMs)))
                .build();
    }

    public void updateRuntimeCredentials(String baseUrl, String apiKey, String model) {
        RuntimeConfig current = runtimeConfig.get();
        String nextBase = (baseUrl != null && !baseUrl.isBlank()) ? trimSlash(baseUrl.trim()) : current.baseUrl();
        validateSafeExternalUrl(nextBase);
        String nextKey = (apiKey != null) ? apiKey.trim() : current.apiKey();
        String nextModel = (model != null && !model.isBlank()) ? model.trim() : current.model();
        runtimeConfig.set(new RuntimeConfig(nextBase, nextKey, nextModel));
        log.info("Updated DeepSeek runtime config baseUrl={} model={} keyConfigured={}",
                nextBase, nextModel, !nextKey.isEmpty());
    }

    public String maskedKeyPreview() {
        String key = runtimeConfig.get().apiKey();
        if (key == null || key.isBlank()) {
            return "UNSET";
        }
        if (key.length() <= 8) {
            return "sk-****";
        }
        return key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }

    public String currentModel() {
        return runtimeConfig.get().model();
    }

    public String currentBaseUrl() {
        return runtimeConfig.get().baseUrl();
    }

    @Override
    public String providerCode() {
        return "deepseek";
    }

    @Override
    public boolean isAvailable() {
        String key = runtimeConfig.get().apiKey();
        return key != null && !key.isBlank();
    }

    @Override
    public String statusDescription() {
        RuntimeConfig cfg = runtimeConfig.get();
        return isAvailable()
                ? "DeepSeek Ready (" + cfg.model() + ", key=" + maskedKeyPreview() + ")"
                : "DeepSeek API Key 未配置 (可在环境变量 DEEPSEEK_API_KEY 或控制台顶部注入)";
    }

    @Override
    public WikiLlmModels.WikiCompileResult compileAsset(WikiLlmModels.WikiCompileContext context) {
        if (!isAvailable()) {
            throw new BizException(ErrorCode.LLM_PROVIDER_ERROR, "DeepSeek API Key 未配置，请先设置 DEEPSEEK_API_KEY 或切换 deterministic 模式");
        }
        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("Task: Compile the following newly ingested raw asset into AssetWiki tiers and graph links.\n");
        userPrompt.append("Current Asset: slug=").append(context.slug())
                .append(", title=").append(context.title())
                .append(", type=").append(context.assetType())
                .append(", source=").append(context.rawSourceName()).append("\n\n");
        userPrompt.append("Existing Catalog Peers (for cross-linking and contradiction check):\n");
        for (WikiLlmModels.CatalogPeerSummary peer : context.existingCatalog()) {
            if (peer.nodeId() == context.nodeId()) {
                continue;
            }
            userPrompt.append("- slug: ").append(peer.slug())
                    .append(" | title: ").append(peer.title())
                    .append(" | type: ").append(peer.assetType())
                    .append(" | color: ").append(peer.primaryColorHex())
                    .append(" | L0: ").append(peer.l0Summary()).append("\n");
            if (peer.l1Outline() != null && !peer.l1Outline().isBlank()) {
                userPrompt.append("  L1 Facts: ").append(peer.l1Outline().replace("\n", " / ")).append("\n");
            }
        }
        userPrompt.append("\nRaw Immutable Source Content:\n```\n").append(context.rawText()).append("\n```\n\n");
        userPrompt.append("""
                Return strict JSON with exact keys:
                {
                  "l0Summary": "string (<=120 chars)",
                  "primaryColorHex": "string (e.g. #00C896 or empty string)",
                  "l1Outline": "string (3-5 markdown bullet lines)",
                  "l2CompiledMd": "string (full markdown page with [[slug]] citations)",
                  "edges": [{"targetSlug": "string", "linkType": "REFERENCES|DERIVED_FROM|CONTRADICTS|SUPERSEDES", "relationNote": "string"}],
                  "contradictionNotes": ["string"]
                }
                """);

        ChatCallOutcome outcome = callDeepSeekJson(userPrompt.toString());
        try {
            JsonNode root = objectMapper.readTree(outcome.jsonContent());
            String l0 = textOrDefault(root, "l0Summary", context.title() + " 编译摘要");
            if (l0.length() > 500) {
                l0 = l0.substring(0, 500);
            }
            String hex = textOrDefault(root, "primaryColorHex", extractFirstHex(context.rawText()));
            String l1 = textOrDefault(root, "l1Outline", "- 已由 DeepSeek 编译核心事实");
            String l2 = textOrDefault(root, "l2CompiledMd", "# " + context.title() + "\n\n" + l1);

            List<WikiLlmModels.CompiledEdgeDraft> edges = new ArrayList<>();
            JsonNode edgesNode = root.path("edges");
            if (edgesNode.isArray()) {
                for (JsonNode e : edgesNode) {
                    String targetSlug = textOrDefault(e, "targetSlug", "");
                    if (!targetSlug.isBlank() && !targetSlug.equals(context.slug())) {
                        edges.add(new WikiLlmModels.CompiledEdgeDraft(
                                targetSlug.trim(),
                                textOrDefault(e, "linkType", "REFERENCES").toUpperCase(),
                                truncate(textOrDefault(e, "relationNote", "DeepSeek 编译关联"), 240)
                        ));
                    }
                }
            }

            List<String> contradictions = new ArrayList<>();
            JsonNode cNode = root.path("contradictionNotes");
            if (cNode.isArray()) {
                for (JsonNode item : cNode) {
                    if (item.isTextual() && !item.asText().isBlank()) {
                        contradictions.add(truncate(item.asText().trim(), 480));
                    }
                }
            }

            return new WikiLlmModels.WikiCompileResult(
                    "deepseek:" + runtimeConfig.get().model(),
                    l0,
                    truncate(hex, 16),
                    l1,
                    l2,
                    edges,
                    contradictions,
                    outcome.promptCacheHitTokens()
            );
        } catch (Exception ex) {
            throw new BizException(ErrorCode.LLM_PROVIDER_ERROR, "Failed to parse DeepSeek compile JSON: " + ex.getMessage());
        }
    }

    @Override
    public WikiLlmModels.WikiQueryAnswer answerWithContext(WikiLlmModels.WikiQueryPrompt prompt) {
        if (!isAvailable()) {
            throw new BizException(ErrorCode.LLM_PROVIDER_ERROR, "DeepSeek API Key 未配置，请先设置 DEEPSEEK_API_KEY 或切换 deterministic 模式");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Task: Answer the user/agent task strictly grounded in the progressively loaded AssetWiki context below.\n");
        sb.append("Token Budget Ceiling: ").append(prompt.tokenBudget()).append(" tokens.\n");
        if (!prompt.activeAlerts().isEmpty()) {
            sb.append("\nActive Governance / Lint Alerts (MUST warn user if relevant):\n");
            for (String alert : prompt.activeAlerts()) {
                sb.append("- [ALERT] ").append(alert).append("\n");
            }
        }
        sb.append("\nProgressively Loaded Context Slices (L0 -> L1 -> L2):\n");
        for (WikiLlmModels.ProgressiveContextSlice slice : prompt.contextSlices()) {
            sb.append("--- [").append(slice.loadedTier()).append("] slug=").append(slice.slug())
                    .append(" | title=").append(slice.title())
                    .append(" | type=").append(slice.assetType())
                    .append(" | status=").append(slice.compileStatus()).append(" ---\n")
                    .append(slice.content()).append("\n\n");
        }
        sb.append("User Question / Creation Brief:\n").append(prompt.question()).append("\n\n");
        sb.append("""
                Return strict JSON with exact keys:
                {
                  "answerMarkdown": "string (detailed grounded response in Markdown, referencing [[slug]] explicitly and highlighting any conflict/stale warnings)",
                  "citedSlugs": ["slug1", "slug2"],
                  "suggestedArtifactTitle": "string (concise title if saved back as an Agent Artifact)"
                }
                """);

        ChatCallOutcome outcome = callDeepSeekJson(sb.toString());
        try {
            JsonNode root = objectMapper.readTree(outcome.jsonContent());
            String answer = textOrDefault(root, "answerMarkdown", "未生成有效内容");
            List<String> cited = new ArrayList<>();
            JsonNode citedNode = root.path("citedSlugs");
            if (citedNode.isArray()) {
                for (JsonNode c : citedNode) {
                    if (c.isTextual() && !c.asText().isBlank()) {
                        cited.add(c.asText().trim());
                    }
                }
            }
            String title = textOrDefault(root, "suggestedArtifactTitle", "Agent 生成方案产物");
            return new WikiLlmModels.WikiQueryAnswer(
                    "deepseek:" + runtimeConfig.get().model(),
                    answer,
                    cited,
                    truncate(title, 120),
                    outcome.promptCacheHitTokens()
            );
        } catch (Exception ex) {
            throw new BizException(ErrorCode.LLM_PROVIDER_ERROR, "Failed to parse DeepSeek query JSON: " + ex.getMessage());
        }
    }

    private record ChatCallOutcome(String jsonContent, int promptCacheHitTokens) {
    }

    private ChatCallOutcome callDeepSeekJson(String userContent) {
        RuntimeConfig cfg = runtimeConfig.get();
        String endpoint = cfg.baseUrl() + "/chat/completions";

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", cfg.model());
        body.put("temperature", 0.2);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(
                Map.of("role", "system", "content", STATIC_WIKI_SCHEMA_PROMPT),
                Map.of("role", "user", "content", userContent)
        ));

        String payload;
        try {
            payload = objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "Failed to serialize LLM request");
        }

        int attempt = 0;
        Exception lastErr = null;
        while (attempt <= maxRetries) {
            attempt++;
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .timeout(Duration.ofMillis(readTimeoutMs))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + cfg.apiKey())
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();

                HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                int status = resp.statusCode();
                if (status >= 200 && status < 300) {
                    JsonNode respRoot = objectMapper.readTree(resp.body());
                    String content = respRoot.path("choices").path(0).path("message").path("content").asText("");
                    int cacheHit = respRoot.path("usage").path("prompt_cache_hit_tokens").asInt(0);
                    return new ChatCallOutcome(content, cacheHit);
                }
                if (status == 429 || status >= 500) {
                    lastErr = new RuntimeException("DeepSeek HTTP " + status);
                    if (attempt <= maxRetries) {
                        backoffSleep(attempt);
                        continue;
                    }
                }
                throw new BizException(ErrorCode.LLM_PROVIDER_ERROR, "DeepSeek API rejected request with HTTP " + status);
            } catch (BizException be) {
                throw be;
            } catch (Exception ex) {
                lastErr = ex;
                if (attempt <= maxRetries) {
                    backoffSleep(attempt);
                }
            }
        }
        throw new BizException(ErrorCode.LLM_PROVIDER_ERROR,
                "DeepSeek API call failed after " + attempt + " attempts: " + (lastErr != null ? lastErr.getMessage() : "unknown"));
    }

    private void backoffSleep(int attempt) {
        long baseMs = 300L * (1L << (attempt - 1));
        long jitterMs = ThreadLocalRandom.current().nextLong(50, 200);
        try {
            Thread.sleep(baseMs + jitterMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * OWASP ASVS SSRF defense: only HTTPS to public hosts allowed; blocks loopback, private, link-local, metadata IPs.
     */
    private void validateSafeExternalUrl(String rawUrl) {
        try {
            URI uri = URI.create(rawUrl);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(scheme) || host == null || host.isBlank()) {
                throw new BizException(ErrorCode.BAD_REQUEST, "LLM baseUrl must use HTTPS with a valid hostname");
            }
            String lower = host.toLowerCase();
            if ("localhost".equals(lower) || lower.endsWith(".local") || lower.endsWith(".internal") || "169.254.169.254".equals(lower)) {
                throw new BizException(ErrorCode.BAD_REQUEST, "SSRF blocked: internal or metadata host not allowed");
            }
            // Only resolve DNS if literal IP is passed; avoid blocking startup when offline for known api.deepseek.com
            if (!"api.deepseek.com".equals(lower)) {
                InetAddress addr = InetAddress.getByName(host);
                if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress() || addr.isAnyLocalAddress()) {
                    throw new BizException(ErrorCode.BAD_REQUEST, "SSRF blocked: private network address not allowed");
                }
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Invalid LLM baseUrl: " + e.getMessage());
        }
    }

    private static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String textOrDefault(JsonNode node, String field, String fallback) {
        JsonNode v = node.path(field);
        return (v.isTextual() && !v.asText().isBlank()) ? v.asText().trim() : fallback;
    }

    private static String extractFirstHex(String text) {
        if (text == null) {
            return "";
        }
        Matcher m = HEX_COLOR_PATTERN.matcher(text);
        return m.find() ? m.group().toUpperCase() : "";
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}

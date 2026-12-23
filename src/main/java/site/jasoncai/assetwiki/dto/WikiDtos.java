package site.jasoncai.assetwiki.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;

/** 对外 API 的请求/响应 DTO 契约：record 只承载字段与 Bean Validation，不含业务逻辑。 */
public final class WikiDtos {

    private WikiDtos() {
    }

    // --- 发现层（L0）：目录节点摘要 ---
    public record L0NodeItem(
            long id,
            long parentId,
            String materializedPath,
            int depth,
            String assetType,
            String assetTypeLabel,
            String compileStatus,
            String compileStatusLabel,
            String slug,
            String title,
            String l0Summary,
            String primaryColorHex,
            int tokenEstimateL0,
            int tokenEstimateL1,
            int tokenEstimateL2,
            int userPermMask,
            LocalDateTime updatedAt
    ) {
    }

    public record DiscoverTreeResponse(
            long tenantId,
            String principalKey,
            String principalDisplayName,
            boolean cacheHit,
            int visibleNodeCount,
            long nextCursorId,
            int totalL0Tokens,
            int totalFullL2Tokens,
            double l0CompressionSavingsPct,
            List<L0NodeItem> nodes
    ) {
    }

    // --- 激活层（L1）：定向加载大纲与 1 跳关系 ---
    public record ActivateRequest(
            @NotEmpty(message = "nodeIds must not be empty")
            @Size(max = 50, message = "nodeIds batch size must be <= 50")
            List<Long> nodeIds
    ) {
    }

    public record EdgeView(
            long id,
            long sourceNodeId,
            long targetNodeId,
            String linkType,
            String linkTypeLabel,
            String relationNote,
            String createdBy
    ) {
        public EdgeView(long id, long sourceNodeId, long targetNodeId, String linkType, String linkTypeLabel, String relationNote) {
            this(id, sourceNodeId, targetNodeId, linkType, linkTypeLabel, relationNote, "");
        }
    }

    public record ActivatedNodeItem(
            long id,
            String slug,
            String title,
            String assetType,
            String compileStatus,
            String primaryColorHex,
            String l0Summary,
            String l1Outline,
            String compilerProvider,
            int tokenEstimateL1,
            int tokenEstimateL2,
            LocalDateTime updatedAt
    ) {
    }

    public record ActivateNodesResponse(
            int activatedCount,
            int activatedL1Tokens,
            int avoidedL2Tokens,
            List<ActivatedNodeItem> nodes,
            List<EdgeView> bidirectionalLinks
    ) {
    }

    // --- 执行层（L2）：完整编译正文与原始资料 ---
    public record ExecuteNodeResponse(
            long id,
            long parentId,
            String materializedPath,
            String slug,
            String title,
            String assetType,
            String compileStatus,
            String primaryColorHex,
            String l0Summary,
            String l1Outline,
            String l2CompiledMd,
            String compilerProvider,
            int version,
            int tokenEstimateL2,
            String rawSourceName,
            String rawText,
            List<EdgeView> links,
            LocalDateTime updatedAt
    ) {
    }

    // --- 摄入原始资料并触发异步编译（支持插入时附带初始手动连边与插入拓扑回执） ---
    public record InitialLinkDraft(
            @NotNull(message = "targetNodeId is required")
            @Min(value = 1, message = "targetNodeId must be >= 1")
            Long targetNodeId,

            @NotBlank(message = "linkType is required")
            @Pattern(regexp = "(?i)(REFERENCES|DERIVED_FROM|CONTRADICTS|SUPERSEDES)",
                    message = "linkType must be REFERENCES, DERIVED_FROM, CONTRADICTS or SUPERSEDES")
            String linkType,

            @Size(max = 255, message = "relationNote length <= 255")
            String relationNote
    ) {
    }

    public record ConnectedEdgeTrace(
            long edgeId,
            String direction, // OUTBOUND or INBOUND
            long peerNodeId,
            String peerSlug,
            String peerTitle,
            String linkType,
            String linkTypeLabel,
            String origin, // COMPILER_PARSED or USER_DECLARED
            String relationNote
    ) {
    }

    public record CascadedNodeTrace(
            long nodeId,
            String slug,
            String title,
            String newStatus,
            String reason
    ) {
    }

    public record NodeInsertionTrace(
            String operationMode, // CREATED_NEW_NODE or APPENDED_RAW_VERSION or DEDUPLICATED
            long nodeId,
            String slug,
            String title,
            String assetType,
            int nodeVersion,
            long parentId,
            String parentSlug,
            String parentTitle,
            String materializedPath,
            int depth,
            long rawSourceId,
            String sourceName,
            List<ConnectedEdgeTrace> connectedEdges,
            List<CascadedNodeTrace> cascadedNodes,
            List<String> conflictMessages
    ) {
    }

    public record IngestAssetRequest(
            @NotNull(message = "parentId is required")
            @Min(value = 0, message = "parentId must be >= 0")
            Long parentId,

            @NotBlank(message = "slug is required")
            @Size(max = 100, message = "slug length <= 100")
            @Pattern(regexp = "^[a-zA-Z0-9_-]+$", message = "slug only allows alphanumeric, hyphen, underscore")
            String slug,

            @NotBlank(message = "title is required")
            @Size(max = 200, message = "title length <= 200")
            String title,

            @Min(value = 1, message = "assetType invalid")
            @Max(value = 7, message = "assetType invalid")
            int assetType,

            @NotBlank(message = "sourceName is required")
            @Size(max = 200, message = "sourceName length <= 200")
            String sourceName,

            @NotBlank(message = "rawText is required")
            @Size(max = 65535, message = "rawText length <= 64KB")
            String rawText,

            @NotBlank(message = "idempotencyKey is required")
            @Size(max = 120, message = "idempotencyKey length <= 120")
            String idempotencyKey,

            String preferredProvider,
            boolean compileImmediately,

            @Size(max = 20, message = "initialLinks size <= 20")
            List<InitialLinkDraft> initialLinks
    ) {
        public IngestAssetRequest(Long parentId,
                                  String slug,
                                  String title,
                                  int assetType,
                                  String sourceName,
                                  String rawText,
                                  String idempotencyKey,
                                  String preferredProvider,
                                  boolean compileImmediately) {
            this(parentId, slug, title, assetType, sourceName, rawText, idempotencyKey,
                    preferredProvider, compileImmediately, List.of());
        }
    }

    public record IngestAssetResponse(
            long nodeId,
            long rawSourceId,
            long outboxEventId,
            String slug,
            String compileStatus,
            boolean deduplicatedByIdempotency,
            NodeInsertionTrace insertionTrace
    ) {
        public IngestAssetResponse(long nodeId,
                                   long rawSourceId,
                                   long outboxEventId,
                                   String slug,
                                   String compileStatus,
                                   boolean deduplicatedByIdempotency) {
            this(nodeId, rawSourceId, outboxEventId, slug, compileStatus, deduplicatedByIdempotency, null);
        }
    }

    // --- 资产解冲突工作台 DTO ---
    public record ConflictPeerCard(
            long nodeId,
            String slug,
            String title,
            String assetType,
            String compileStatus,
            int version,
            String primaryColorHex,
            String l0Summary,
            String l1Outline
    ) {
    }

    public record ConflictContextResponse(
            ConflictPeerCard currentNode,
            List<ConflictPeerCard> conflictingPeers,
            List<EdgeView> contradictEdges,
            List<LintIssueView> openIssues,
            List<CascadedNodeTrace> impactedDownstreamNodes,
            String latestRawText
    ) {
    }

    public record ResolveConflictRequest(
            @NotBlank(message = "strategy is required")
            @Pattern(regexp = "(?i)(SUPERSEDE_PEER|KEEP_PEER_ARCHIVE_CURRENT|COEXIST_EXEMPT|EDIT_RAW_AND_RECOMPILE)",
                    message = "strategy must be SUPERSEDE_PEER, KEEP_PEER_ARCHIVE_CURRENT, COEXIST_EXEMPT or EDIT_RAW_AND_RECOMPILE")
            String strategy,

            Long peerNodeId,
            Integer expectedVersion,
            boolean healDownstreamStale,

            @Size(max = 240, message = "resolutionNote length <= 240")
            String resolutionNote,

            @Size(max = 65535, message = "updatedRawText length <= 64KB")
            String updatedRawText
    ) {
    }

    public record ResolveConflictResponse(
            String strategyApplied,
            long primaryNodeId,
            String primaryNodeSlug,
            String primaryNodeNewStatus,
            Long peerNodeId,
            String peerNodeSlug,
            String peerNodeNewStatus,
            String edgeTransitionSummary,
            int resolvedIssueCount,
            List<CascadedNodeTrace> healedDownstreamNodes
    ) {
    }

    // --- 手动重编与手动关系边 ---
    public record RecompileNodeResponse(
            long nodeId,
            long rawSourceId,
            long outboxEventId,
            String slug,
            String compileStatus,
            boolean compileImmediately
    ) {
    }

    public record CreateLinkRequest(
            @NotNull(message = "sourceNodeId is required")
            @Min(value = 1, message = "sourceNodeId must be >= 1")
            Long sourceNodeId,

            @NotNull(message = "targetNodeId is required")
            @Min(value = 1, message = "targetNodeId must be >= 1")
            Long targetNodeId,

            @NotBlank(message = "linkType is required")
            @Pattern(regexp = "(?i)(REFERENCES|DERIVED_FROM|CONTRADICTS|SUPERSEDES)",
                    message = "linkType must be REFERENCES, DERIVED_FROM, CONTRADICTS or SUPERSEDES")
            String linkType,

            @Size(max = 255, message = "relationNote length <= 255")
            String relationNote
    ) {
    }

    public record CreateLinkResponse(
            long id,
            long sourceNodeId,
            long targetNodeId,
            String linkType,
            String linkTypeLabel,
            String relationNote,
            boolean duplicated
    ) {
    }

    // --- 渐进式问答与产物复利回写 ---
    public record ProgressiveQueryRequest(
            @NotBlank(message = "question is required")
            @Size(max = 2000, message = "question length <= 2000")
            String question,

            @Min(value = 200, message = "tokenBudget must be >= 200")
            @Max(value = 16000, message = "tokenBudget must be <= 16000")
            int tokenBudget,

            String preferredProvider,
            boolean commitAsArtifact,
            Long artifactParentId,
            String idempotencyKey,
            String freshnessPolicy
    ) {
        public ProgressiveQueryRequest(String question,
                                       int tokenBudget,
                                       String preferredProvider,
                                       boolean commitAsArtifact,
                                       Long artifactParentId,
                                       String idempotencyKey) {
            this(question, tokenBudget, preferredProvider, commitAsArtifact, artifactParentId, idempotencyKey, null);
        }
    }

    public record ContextBudgetBreakdown(
            int visibleCorpusNodes,
            int fullCorpusL2Tokens,
            int discoveryL0Tokens,
            int activatedL1Count,
            int activatedL1Tokens,
            int executedL2Count,
            int executedL2Tokens,
            int totalInjectedTokens,
            double tokenSavedPct
    ) {
    }

    public record LoadedNodeTrace(
            long nodeId,
            String slug,
            String title,
            String tierLoaded,
            String compileStatus,
            int tokensUsed
    ) {
    }

    public record ProgressiveQueryResponse(
            String providerUsed,
            int promptCacheHitTokens,
            String answerMarkdown,
            List<String> citedSlugs,
            List<String> governanceAlerts,
            ContextBudgetBreakdown budgetBreakdown,
            List<LoadedNodeTrace> loadedTraces,
            Long committedArtifactNodeId,
            String committedArtifactSlug
    ) {
    }

    // --- 显式提交 Agent 产物 ---
    public record CommitArtifactRequest(
            @NotNull(message = "parentId is required")
            Long parentId,

            @NotBlank(message = "title is required")
            @Size(max = 200)
            String title,

            @NotBlank(message = "markdownContent is required")
            @Size(max = 65535)
            String markdownContent,

            @Size(max = 30)
            List<String> derivedFromSlugs,

            @NotBlank(message = "idempotencyKey is required")
            @Size(max = 120)
            String idempotencyKey,

            Boolean allowQuarantinedDraft
    ) {
        public CommitArtifactRequest(Long parentId,
                                     String title,
                                     String markdownContent,
                                     List<String> derivedFromSlugs,
                                     String idempotencyKey) {
            this(parentId, title, markdownContent, derivedFromSlugs, idempotencyKey, Boolean.FALSE);
        }
    }

    public record CommitArtifactResponse(
            long artifactNodeId,
            String slug,
            int derivedEdgeCount,
            boolean deduplicated
    ) {
    }

    // --- 治理 Lint 与审计日志 ---
    public record LintIssueView(
            long id,
            long primaryNodeId,
            String primaryNodeSlug,
            String primaryNodeTitle,
            long relatedNodeId,
            String relatedNodeSlug,
            String issueType,
            String issueTypeLabel,
            int severity,
            String detailMsg,
            LocalDateTime createdAt
    ) {
    }

    public record LintReportResponse(
            int totalOpenIssues,
            int contradictionCount,
            int staleCount,
            int orphanCount,
            int brokenLinkCount,
            List<LintIssueView> issues
    ) {
    }

    public record WikiLogView(
            long id,
            long nodeId,
            String actionType,
            String actor,
            String summary,
            LocalDateTime createdAt
    ) {
    }

    public record ProviderUpdateRequest(
            String defaultProvider,
            String baseUrl,
            String apiKey,
            String model
    ) {
    }
}

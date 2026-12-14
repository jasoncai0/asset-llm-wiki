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

public final class WikiDtos {

    private WikiDtos() {
    }

    // --- Discovery (L0) ---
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

    // --- Activation (L1) ---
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
            String relationNote
    ) {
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

    // --- Execution (L2) ---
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

    // --- Ingest Raw Asset ---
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
            boolean compileImmediately
    ) {
    }

    public record IngestAssetResponse(
            long nodeId,
            long rawSourceId,
            long outboxEventId,
            String slug,
            String compileStatus,
            boolean deduplicatedByIdempotency
    ) {
    }

    // --- Progressive Query & Compounding Writeback ---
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
            String idempotencyKey
    ) {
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

    // --- Commit Artifact Explicitly ---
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
            String idempotencyKey
    ) {
    }

    public record CommitArtifactResponse(
            long artifactNodeId,
            String slug,
            int derivedEdgeCount,
            boolean deduplicated
    ) {
    }

    // --- Lint & Audit Logs ---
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

package site.jasoncai.assetwiki.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;

/** 防知识腐化（Anti-Knowledge-Rot）REST & MCP 契约 DTO。 */
public final class AntiRotDtos {

    private AntiRotDtos() {
    }

    public record VerifyNodeRequest(
            LocalDateTime extendValidUntil,
            @Min(0) @Max(3650) Integer reviewIntervalDays,
            Integer expectedVersion,
            @Size(max = 240) String note
    ) {
    }

    public record UpdateLifecycleRequest(
            @Min(1) @Max(4) Integer authorityTier,
            LocalDateTime validFrom,
            LocalDateTime validUntil,
            @Min(0) @Max(3650) Integer reviewIntervalDays,
            Integer expectedVersion
    ) {
    }

    public record NodeLifecycleView(
            long nodeId,
            String slug,
            String title,
            String compileStatus,
            String authorityTier,
            String authorityTierLabel,
            String freshnessStatus,
            String freshnessStatusLabel,
            long supersededByNodeId,
            LocalDateTime validFrom,
            LocalDateTime validUntil,
            int reviewIntervalDays,
            LocalDateTime lastVerifiedAt,
            LocalDateTime nextReviewAt,
            int version
    ) {
    }

    public record HealthSnapshotView(
            long id,
            String snapshotType,
            int healthScore,
            int totalActiveNodes,
            int freshNodes,
            int staleNodes,
            int conflictNodes,
            int expiredNodes,
            int quarantinedNodes,
            int draftArtifactNodes,
            int compilerDriftNodes,
            int openHighIssues,
            LocalDateTime createdAt
    ) {
    }

    public record HealthOverviewResponse(
            long tenantId,
            HealthSnapshotView latest,
            List<HealthSnapshotView> history
    ) {
    }

    public record PatrolRunResponse(
            long tenantId,
            boolean dryRun,
            int scannedNodes,
            int scannedLinks,
            int newlyExpiredCount,
            int newlyDueForReviewCount,
            int newlyQuarantinedCount,
            int compilerDriftCount,
            int zombieArtifactCount,
            int orphanCount,
            int brokenLinkCount,
            int healthScore
    ) {
    }

    public record AutoHealResponse(
            long tenantId,
            int eligibleCount,
            int enqueuedCount,
            List<Long> enqueuedNodeIds
    ) {
    }
}

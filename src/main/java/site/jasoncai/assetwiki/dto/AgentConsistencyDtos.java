package site.jasoncai.assetwiki.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Agent 调用 AssetWiki 实现「跨任务生成一致性保证」的请求与审计回执契约。
 */
public final class AgentConsistencyDtos {

    private AgentConsistencyDtos() {
    }

    public record ConsistencyDemoRequest(
            @NotBlank(message = "campaignTheme is required")
            @Size(max = 300, message = "campaignTheme length <= 300")
            String campaignTheme,

            @Size(min = 1, max = 5, message = "channels size must be between 1 and 5")
            List<String> channels,

            boolean strictConflictGate,
            boolean simulateDriftAndAutoRepair,
            boolean includeUnconstrainedBaseline,
            boolean commitPassedArtifacts,
            String preferredProvider
    ) {
    }

    /** 从 AssetWiki 权威活跃节点（排除已被 SUPERSEDES 的旧规范）编译提取出的机器可校验强约束契约。 */
    public record AssetConstraintContract(
            long authorityBrandNodeId,
            String authorityBrandSlug,
            String authorityBrandTitle,
            int authorityBrandVersion,
            String requiredPrimaryColorHex,
            List<String> forbiddenColors,
            String requiredTypography,
            int minWhitespacePct,
            Long characterNodeId,
            String characterSlug,
            String characterTitle,
            List<String> requiredCharacterAnchors,
            List<String> forbiddenElements
    ) {
    }

    public record AgentToolStepTrace(
            int stepNo,
            String stage,
            String toolName,
            String detail,
            int sqlExecuted
    ) {
    }

    public record RuleAssertionResult(
            String ruleCode,
            String ruleName,
            boolean passed,
            String expectedConstraint,
            String actualObserved,
            String diagnostic
    ) {
    }

    public record ChannelGenerationAttempt(
            int attemptNo,
            boolean simulatedDriftInjected,
            String appliedColorHex,
            String typographyUsed,
            int whitespacePct,
            List<String> citedSlugs,
            String briefMarkdown,
            boolean passedAllAssertions,
            List<RuleAssertionResult> assertions
    ) {
    }

    public record ChannelDeliverableResult(
            String channelName,
            boolean finalConsistent,
            int attemptCount,
            boolean autoRepairedByGuardrail,
            List<ChannelGenerationAttempt> attempts,
            Long committedArtifactNodeId,
            String committedArtifactSlug
    ) {
    }

    /** 无 AssetWiki 约束的裸跑 Agent 对照样本，用于直观对比色值、版式和角色设定的跨任务漂移。 */
    public record UnconstrainedBaselineSample(
            String channelName,
            String driftedColorHex,
            String driftedTypography,
            int driftedWhitespacePct,
            String briefExcerpt,
            List<String> violatedConstraints
    ) {
    }

    public record ConsistencyDemoResponse(
            String gateStatus, // PASSED_ALL_CONSISTENT | BLOCKED_BY_ASSET_CONFLICT | VIOLATION_REMAINING
            String providerUsed,
            Long blockingConflictNodeId,
            String blockingConflictSlug,
            String blockingConflictMessage,
            AssetConstraintContract contract,
            List<AgentToolStepTrace> agentToolSteps,
            List<ChannelDeliverableResult> deliverables,
            int constrainedConsistencyScorePct,
            List<UnconstrainedBaselineSample> unconstrainedBaseline,
            int unconstrainedConsistencyScorePct
    ) {
    }
}

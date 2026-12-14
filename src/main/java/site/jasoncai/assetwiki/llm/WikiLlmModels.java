package site.jasoncai.assetwiki.llm;

import java.util.List;

/** LLM 输入/输出模型：编译上下文、编译结果（含关系边草稿）与渐进问答上下文切片。 */
public final class WikiLlmModels {

    private WikiLlmModels() {
    }

    public record CatalogPeerSummary(
            long nodeId,
            String slug,
            String title,
            String assetType,
            String l0Summary,
            String primaryColorHex,
            String l1Outline
    ) {
    }

    public record WikiCompileContext(
            long tenantId,
            long nodeId,
            String slug,
            String title,
            String assetType,
            String rawSourceName,
            String rawText,
            List<CatalogPeerSummary> existingCatalog
    ) {
    }

    public record CompiledEdgeDraft(
            String targetSlug,
            String linkType, // REFERENCES, DERIVED_FROM, CONTRADICTS, SUPERSEDES
            String relationNote
    ) {
    }

    public record WikiCompileResult(
            String providerUsed,
            String l0Summary,
            String primaryColorHex,
            String l1Outline,
            String l2CompiledMd,
            List<CompiledEdgeDraft> edges,
            List<String> contradictionNotes,
            int promptCacheHitTokens
    ) {
    }

    public record ProgressiveContextSlice(
            long nodeId,
            String slug,
            String title,
            String assetType,
            String compileStatus,
            String loadedTier, // L0, L1, L2
            String content,
            int tokenCount
    ) {
    }

    public record WikiQueryPrompt(
            String question,
            int tokenBudget,
            List<ProgressiveContextSlice> contextSlices,
            List<String> activeAlerts
    ) {
    }

    public record WikiQueryAnswer(
            String providerUsed,
            String answerMarkdown,
            List<String> citedSlugs,
            String suggestedArtifactTitle,
            int promptCacheHitTokens
    ) {
    }
}

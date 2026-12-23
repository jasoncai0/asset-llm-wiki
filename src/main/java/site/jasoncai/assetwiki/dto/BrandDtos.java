package site.jasoncai.assetwiki.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;

import java.util.List;

/** 品牌实体识别与范围内检索的 API / MCP 契约。 */
public final class BrandDtos {

    private BrandDtos() {
    }

    public record RegisterBrandRequest(
            @NotNull(message = "nodeId is required") Long nodeId,
            @NotBlank(message = "canonicalName is required") @Size(max = 128) String canonicalName,
            Long parentBrandNodeId,
            @Size(max = 50) List<String> aliases,
            @Size(max = 1024) String cardText,
            Integer source,
            @Min(value = 0, message = "status must be 0 or 1") Integer status
    ) {
    }

    public record AddAliasRequest(
            @NotBlank(message = "alias is required") @Size(max = 128) String alias,
            String aliasType,
            @DecimalMin(value = "0.0", inclusive = false, message = "weight must be greater than 0")
            @DecimalMax(value = "1.0", message = "weight must be <= 1")
            Double weight
    ) {
    }

    public record BrandAliasView(long id, String alias, String normalizedAlias, String aliasType, double weight, int status) {
    }

    public record BrandView(
            long nodeId,
            long tenantId,
            String canonicalName,
            String normalizedName,
            long parentBrandNodeId,
            int status,
            String card,
            int cardTokenEstimate,
            List<BrandAliasView> aliases
    ) {
    }

    public record IdentifyRequest(
            @NotBlank(message = "query is required") @Size(max = 256) String query,
            String hintAssetType,
            String scope,
            Integer topK
    ) {
    }

    public record Evidence(String channel, String detail, double score) {
    }

    public record CandidateBrand(
            long nodeId,
            String canonicalName,
            String path,
            String card,
            double score,
            boolean aliasHit,
            String why
    ) {
    }

    public record IdentifyResponse(
            String resolution,
            String scope,
            Long resolvedNodeId,
            String canonicalName,
            String card,
            double confidence,
            List<Evidence> evidence,
            List<CandidateBrand> candidates,
            String next
    ) {
    }

    public record SearchAssetsRequest(
            @NotBlank(message = "query is required") @Size(max = 256) String query,
            @NotBlank(message = "scope is required") String scope,
            Integer tokenBudget,
            Integer limit,
            Boolean includeL1,
            String freshnessPolicy
    ) {
        public SearchAssetsRequest(String query, String scope, Integer tokenBudget, Integer limit, Boolean includeL1) {
            this(query, scope, tokenBudget, limit, includeL1, null);
        }
    }

    public record SearchItem(
            long nodeId,
            String title,
            String slug,
            String path,
            String assetType,
            String assetTypeLabel,
            String l0Text,
            String l1Text,
            double score,
            String matchChannel,
            int tokenEstimate,
            long brandNodeId,
            String authorityTier,
            String freshnessStatus,
            long supersededByNodeId,
            String staleReason
    ) {
        public SearchItem(long nodeId, String title, String slug, String path, String assetType, String assetTypeLabel,
                          String l0Text, String l1Text, double score, String matchChannel, int tokenEstimate, long brandNodeId) {
            this(nodeId, title, slug, path, assetType, assetTypeLabel, l0Text, l1Text, score, matchChannel, tokenEstimate,
                    brandNodeId, "VERIFIED_DERIVED", "FRESH", 0L, "");
        }
    }

    public record SearchResponse(
            String scope,
            List<SearchItem> items,
            int usedTokens,
            boolean truncated,
            String next
    ) {
    }
}

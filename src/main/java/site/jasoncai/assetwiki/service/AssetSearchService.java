package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetBrandEntity;
import site.jasoncai.assetwiki.domain.AssetNodeContentEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.AuthorityTier;
import site.jasoncai.assetwiki.domain.FreshnessPolicy;
import site.jasoncai.assetwiki.domain.FreshnessStatus;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.mapper.AssetBrandMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeContentMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 在给定 scope 内按词面匹配资产，并在 tokenBudget 内装入 L0/L1 文本。
 * scope 是硬边界：先解析 scope，再在子树内候选，不跨租户、不跨子树。候选上限 2000，超出时截断并标记。
 */
@Service
public class AssetSearchService {

    private static final int MAX_CANDIDATES = 2000;
    private static final int MAX_TOKEN_BUDGET = 1500;
    private static final int DEFAULT_TOKEN_BUDGET = 800;
    private static final int MAX_LIMIT = 10;
    private static final int DEFAULT_LIMIT = 5;

    private final AssetNodeMapper assetNodeMapper;
    private final AssetNodeContentMapper assetNodeContentMapper;
    private final AssetBrandMapper assetBrandMapper;
    private final PermissionTreeGuard permissionTreeGuard;
    private final BrandAnchorService brandAnchorService;
    private final FreshnessFirewall freshnessFirewall;
    private final UsageStatBuffer usageStatBuffer;

    public AssetSearchService(AssetNodeMapper assetNodeMapper,
                             AssetNodeContentMapper assetNodeContentMapper,
                             AssetBrandMapper assetBrandMapper,
                             PermissionTreeGuard permissionTreeGuard,
                             BrandAnchorService brandAnchorService,
                             FreshnessFirewall freshnessFirewall,
                             UsageStatBuffer usageStatBuffer) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetNodeContentMapper = assetNodeContentMapper;
        this.assetBrandMapper = assetBrandMapper;
        this.permissionTreeGuard = permissionTreeGuard;
        this.brandAnchorService = brandAnchorService;
        this.freshnessFirewall = freshnessFirewall;
        this.usageStatBuffer = usageStatBuffer;
    }

    public record Scope(String uri, long nodeId, String prefix) {
        public boolean tenantWide() {
            return nodeId == 0L;
        }
    }

    /** 解析 asset://tenant | asset://brand/{id} | asset://node/{id}。 */
    public Scope parseScope(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "scope is required");
        }
        String scope = rawScope.trim();
        if ("asset://tenant".equals(scope)) {
            return new Scope(scope, 0L, null);
        }
        String prefix = "asset://brand/";
        if (scope.startsWith(prefix)) {
            return new Scope(scope, parseId(scope.substring(prefix.length())), null);
        }
        prefix = "asset://node/";
        if (scope.startsWith(prefix)) {
            return new Scope(scope, parseId(scope.substring(prefix.length())), null);
        }
        throw new BizException(ErrorCode.BAD_REQUEST,
                "scope must be asset://tenant, asset://brand/{nodeId} or asset://node/{nodeId}");
    }

    public BrandDtos.SearchResponse search(PrincipalContext.AuthPrincipal principal, BrandDtos.SearchAssetsRequest req) {
        long tenantId = principal.tenantId();
        String query = req.query() == null ? "" : req.query().trim();
        if (query.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "query is required");
        }
        Scope scope = parseScope(req.scope());
        int tokenBudget = req.tokenBudget() == null ? DEFAULT_TOKEN_BUDGET : req.tokenBudget();
        tokenBudget = Math.max(50, Math.min(MAX_TOKEN_BUDGET, tokenBudget));
        int limit = req.limit() == null ? DEFAULT_LIMIT : req.limit();
        limit = Math.max(1, Math.min(MAX_LIMIT, limit));
        boolean includeL1 = req.includeL1() == null || req.includeL1();

        PermissionTreeGuard.GrantSnapshot snapshot = permissionTreeGuard.loadSnapshot(principal);
        String prefix = null;
        AssetNodeEntity scopeNode = null;
        if (!scope.tenantWide()) {
            scopeNode = assetNodeMapper.selectById(tenantId, scope.nodeId());
            if (scopeNode == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "scope node not found");
            }
            snapshot.requireAccess(scopeNode, PermBit.DISCOVER_L0_L1);
            if (scope.uri().startsWith("asset://brand/")) {
                AssetBrandEntity brand = assetBrandMapper.selectByNode(tenantId, scope.nodeId());
                if (brand == null || brand.getStatus() == null
                        || brand.getStatus() != AssetBrandEntity.STATUS_ACTIVE) {
                    throw new BizException(ErrorCode.NOT_FOUND, "brand anchor not found or inactive");
                }
            }
            prefix = scopeNode.getMaterializedPath();
        }

        List<AssetNodeEntity> candidates = loadCandidates(tenantId, prefix);
        boolean truncated = candidates.size() >= MAX_CANDIDATES;
        FreshnessPolicy policy = FreshnessPolicy.parseOrDefault(req.freshnessPolicy(), FreshnessPolicy.WARN_STALE);
        List<AssetNodeEntity> visible = new ArrayList<>();
        for (AssetNodeEntity node : candidates) {
            if (snapshot.canAccess(node, PermBit.DISCOVER_L0_L1) && freshnessFirewall.isAllowed(node, policy)) {
                visible.add(node);
            }
        }
        if (visible.isEmpty()) {
            return new BrandDtos.SearchResponse(scope.uri(), List.of(), 0, truncated, null);
        }

        Map<Long, String> l1ByNode = new HashMap<>();
        if (includeL1) {
            List<Long> ids = visible.stream().map(AssetNodeEntity::getId).toList();
            for (List<Long> part : BatchUtils.partition(ids, 1000)) {
                for (AssetNodeContentEntity content : assetNodeContentMapper.selectL1OutlineByNodeIds(tenantId, part)) {
                    if (content.getL1Outline() != null && !content.getL1Outline().isBlank()) {
                        l1ByNode.put(content.getNodeId(), content.getL1Outline());
                    }
                }
            }
        }
        List<String> tokens = queryTokens(query);
        String normalizedQuery = AliasNormalizer.normalize(query);
        String compactQuery = normalizedQuery.replace(" ", "");

        List<Scored> scored = new ArrayList<>();
        for (AssetNodeEntity node : visible) {
            String l1 = l1ByNode.getOrDefault(node.getId(), "");
            Score score = score(node, l1, normalizedQuery, compactQuery, tokens);
            if (score.score > 0) {
                double adjusted = score.score * freshnessFirewall.scoreMultiplier(node);
                scored.add(new Scored(node, l1, new Score(adjusted, score.channel)));
            }
        }
        scored.sort(Comparator.comparingDouble((Scored s) -> s.score.score).reversed()
                .thenComparingLong(s -> s.node.getId()));

        Map<Long, Long> brandOwners = brandAnchorService.resolveOwningBrands(
                scored.stream().map(s -> s.node).toList());
        Map<Long, String> titleById = new HashMap<>();
        for (AssetNodeEntity node : visible) {
            titleById.put(node.getId(), node.getTitle());
        }

        List<BrandDtos.SearchItem> items = new ArrayList<>();
        int usedTokens = 0;
        boolean budgetCut = false;
        for (Scored s : scored) {
            if (items.size() >= limit) {
                if (scored.size() > limit) {
                    truncated = true;
                }
                break;
            }
            int remaining = tokenBudget - usedTokens;
            if (remaining <= 20) {
                truncated = true;
                budgetCut = true;
                break;
            }
            String title = nullToEmpty(s.node.getTitle());
            String l0 = nullToEmpty(s.node.getL0Summary());
            String l1 = includeL1 ? nullToEmpty(s.l1) : "";
            int estimate = estimateItem(title, l0, l1);
            if (estimate > remaining) {
                budgetCut = true;
                l1 = truncateToTokens(l1, Math.max(0, remaining - estimateItem(title, l0, "") - 20));
                estimate = estimateItem(title, l0, l1);
                if (estimate > remaining) {
                    l0 = truncateToTokens(l0, Math.max(0, remaining - estimateItem(title, "", l1) - 20));
                    estimate = estimateItem(title, l0, l1);
                }
                if (estimate > remaining) {
                    truncated = true;
                    break;
                }
            }
            AssetType type = AssetType.fromCode(s.node.getAssetType() == null ? 6 : s.node.getAssetType());
            AuthorityTier tier = AuthorityTier.fromCode(s.node.getAuthorityTier());
            FreshnessStatus fs = FreshnessStatus.fromCode(s.node.getFreshnessStatus());
            items.add(new BrandDtos.SearchItem(
                    s.node.getId(),
                    title,
                    nullToEmpty(s.node.getSlug()),
                    titlePath(s.node.getMaterializedPath(), titleById),
                    type.getNameCode(),
                    type.getLabel(),
                    l0,
                    l1,
                    round4(s.score.score),
                    s.score.channel,
                    estimate,
                    brandOwners.getOrDefault(s.node.getId(), 0L),
                    tier.getNameCode(),
                    fs.getNameCode(),
                    s.node.getSupersededByNodeId() != null ? s.node.getSupersededByNodeId() : 0L,
                    freshnessFirewall.staleWarning(s.node)
            ));
            usedTokens += estimate;
        }
        if (!items.isEmpty()) {
            usageStatBuffer.recordHits(tenantId, items.stream().map(BrandDtos.SearchItem::nodeId).toList());
        }
        if (budgetCut && items.size() < scored.size()) {
            truncated = true;
        }
        String next = truncated
                ? "受 tokenBudget/limit/候选上限截断：请收窄 scope、换更具体的 query，或调高 tokenBudget(<=1500)、limit(<=10) 后重试"
                : null;
        return new BrandDtos.SearchResponse(scope.uri(), items, usedTokens, truncated, next);
    }

    private List<AssetNodeEntity> loadCandidates(long tenantId, String prefix) {
        if (prefix == null) {
            return assetNodeMapper.selectTenantCatalogKeyset(tenantId, 0L, MAX_CANDIDATES);
        }
        return assetNodeMapper.selectSubtreesCatalogKeyset(tenantId, List.of(prefix), 0L, MAX_CANDIDATES);
    }

    private Score score(AssetNodeEntity node, String l1, String normalizedQuery, String compactQuery, List<String> tokens) {
        String title = lower(node.getTitle());
        String slug = lower(node.getSlug());
        String compactTitle = title.replace(" ", "");
        String l0 = lower(node.getL0Summary());
        String l1Lower = lower(l1);
        double score = 0;
        String channel = "none";
        if (!normalizedQuery.isEmpty()) {
            if (title.equals(normalizedQuery) || compactTitle.equals(compactQuery)) {
                score += 100;
                channel = "title";
            } else if (title.contains(normalizedQuery) || compactTitle.contains(compactQuery)) {
                score += 60;
                channel = "title";
            }
        }
        if (!compactQuery.isEmpty() && slug.replace(" ", "").contains(compactQuery)) {
            score += 45;
            if ("none".equals(channel)) {
                channel = "slug";
            }
        }
        if (!compactQuery.isEmpty() && l0.replace(" ", "").contains(compactQuery)) {
            score += 25;
            if ("none".equals(channel)) {
                channel = "l0";
            }
        }
        if (!compactQuery.isEmpty() && l1Lower.replace(" ", "").contains(compactQuery)) {
            score += 12;
            if ("none".equals(channel)) {
                channel = "l1";
            }
        }
        for (String token : tokens) {
            if (token.length() < 2) {
                continue;
            }
            if (title.contains(token)) {
                score += 6;
                if ("none".equals(channel)) {
                    channel = "title";
                }
            }
            if (slug.contains(token)) {
                score += 4;
                if ("none".equals(channel)) {
                    channel = "slug";
                }
            }
            if (l0.contains(token)) {
                score += 2;
                if ("none".equals(channel)) {
                    channel = "l0";
                }
            }
            if (l1Lower.contains(token)) {
                score += 1;
                if ("none".equals(channel)) {
                    channel = "l1";
                }
            }
        }
        return new Score(score, channel);
    }

    private List<String> queryTokens(String query) {
        String normalized = AliasNormalizer.normalize(query);
        Set<String> tokens = new LinkedHashSet<>();
        for (String part : normalized.split(" ")) {
            if (part.length() >= 2) {
                tokens.add(part);
            }
        }
        String compact = normalized.replace(" ", "");
        for (int i = 0; i + 1 < compact.length(); i++) {
            tokens.add(compact.substring(i, i + 2));
        }
        List<String> result = new ArrayList<>(tokens);
        return result.size() > 128 ? result.subList(0, 128) : result;
    }

    private int estimateItem(String title, String l0, String l1) {
        return BatchUtils.estimateTokens(title) + BatchUtils.estimateTokens(l0)
                + BatchUtils.estimateTokens(l1) + 12;
    }

    private String truncateToTokens(String text, int budget) {
        if (text == null || text.isEmpty() || budget <= 0) {
            return "";
        }
        int low = 0;
        int high = text.length();
        while (low < high) {
            int mid = (low + high + 1) / 2;
            if (BatchUtils.estimateTokens(text.substring(0, mid)) <= budget) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return text.substring(0, low);
    }

    private String titlePath(String materializedPath, Map<Long, String> titleById) {
        if (materializedPath == null || materializedPath.isBlank()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (String piece : materializedPath.split("/")) {
            if (piece.isBlank()) {
                continue;
            }
            try {
                long id = Long.parseLong(piece);
                String title = titleById.get(id);
                parts.add(title == null || title.isBlank() ? "#" + id : title);
            } catch (NumberFormatException ignored) {
                // 忽略非数字路径段
            }
        }
        return String.join(" / ", parts);
    }

    private long parseId(String raw) {
        try {
            long id = Long.parseLong(raw.trim());
            if (id <= 0) {
                throw new NumberFormatException();
            }
            return id;
        } catch (NumberFormatException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, "scope nodeId must be a positive integer");
        }
    }

    private String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private record Score(double score, String channel) {
    }

    private record Scored(AssetNodeEntity node, String l1, Score score) {
    }
}

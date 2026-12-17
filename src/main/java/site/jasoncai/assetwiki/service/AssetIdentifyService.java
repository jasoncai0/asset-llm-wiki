package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetAliasEntity;
import site.jasoncai.assetwiki.domain.AssetBrandEntity;
import site.jasoncai.assetwiki.domain.AssetBrandProfileEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.mapper.AssetAliasMapper;
import site.jasoncai.assetwiki.mapper.AssetBrandMapper;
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
 * 资产鉴定式召回：把用户话里的品牌指称解析为唯一品牌锚点，并返回品牌卡与受限 scope。
 * P1 只有别名/字面通道：命中的别名来自 asset_alias（人工、种子、LLM/MINED 审核后），不做向量门禁。
 * 解析失败不阻断后续，调用方用 asset://tenant 做租户内宽召回。
 */
@Service
public class AssetIdentifyService {

    private static final int DEFAULT_TOP_K = 3;
    private static final int MAX_TOP_K = 5;
    private static final double MIN_ALIAS_WEIGHT = 0.75;

    private final AssetAliasMapper assetAliasMapper;
    private final AssetBrandMapper assetBrandMapper;
    private final AssetNodeMapper assetNodeMapper;
    private final PermissionTreeGuard permissionTreeGuard;

    public AssetIdentifyService(AssetAliasMapper assetAliasMapper,
                                AssetBrandMapper assetBrandMapper,
                                AssetNodeMapper assetNodeMapper,
                                PermissionTreeGuard permissionTreeGuard) {
        this.assetAliasMapper = assetAliasMapper;
        this.assetBrandMapper = assetBrandMapper;
        this.assetNodeMapper = assetNodeMapper;
        this.permissionTreeGuard = permissionTreeGuard;
    }

    public BrandDtos.IdentifyResponse identify(PrincipalContext.AuthPrincipal principal, BrandDtos.IdentifyRequest req) {
        long tenantId = principal.tenantId();
        String query = req.query() == null ? "" : req.query().trim();
        if (query.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "query is required");
        }
        int topK = req.topK() == null ? DEFAULT_TOP_K : req.topK();
        topK = Math.max(1, Math.min(MAX_TOP_K, topK));

        String normalized = AliasNormalizer.normalize(query);
        if (normalized.isEmpty()) {
            return unresolved(query, "查询规范化后为空，无法匹配品牌别名");
        }
        String compactQuery = normalized.replace(" ", "");

        List<String> probes = AliasNormalizer.probes(normalized);
        if (!probes.contains(normalized)) {
            List<String> copy = new ArrayList<>(probes);
            if (copy.size() >= 400) {
                copy.remove(copy.size() - 1);
            }
            copy.add(normalized);
            probes = copy;
        }
        List<AssetAliasEntity> aliases = assetAliasMapper.selectActiveByNormalized(tenantId, probes);
        if (aliases.isEmpty()) {
            return unresolved(query, "别名表没有命中任何品牌");
        }

        Map<Long, AliasMatch> byBrand = new HashMap<>();
        for (AssetAliasEntity alias : aliases) {
            String normalizedAlias = alias.getNormalizedAlias();
            if (normalizedAlias == null || normalizedAlias.isBlank()) {
                continue;
            }
            String compactAlias = normalizedAlias.replace(" ", "");
            double ratio;
            boolean exact = normalizedAlias.equals(normalized);
            if (exact) {
                ratio = 1.0;
            } else if (compactQuery.contains(compactAlias)) {
                ratio = Math.min(1.0, (double) compactAlias.length() / Math.max(1, compactQuery.length()));
            } else if (normalized.contains(normalizedAlias)) {
                ratio = Math.min(1.0, (double) normalizedAlias.length() / Math.max(1, normalized.length()));
            } else {
                continue;
            }
            double weight = alias.getWeight() == null ? 0.0 : alias.getWeight().doubleValue();
            if (weight < MIN_ALIAS_WEIGHT) {
                continue;
            }
            double score = weight * (exact ? 1.05 : 0.70 + 0.30 * ratio);
            AliasMatch current = byBrand.get(alias.getNodeId());
            if (current == null || score > current.score) {
                byBrand.put(alias.getNodeId(), new AliasMatch(alias, score, exact));
            }
        }
        if (byBrand.isEmpty()) {
            return unresolved(query, "别名探针未形成有效匹配");
        }

        List<Long> brandIds = new ArrayList<>(byBrand.keySet());
        Map<Long, AssetBrandEntity> brands = new HashMap<>();
        List<AssetBrandEntity> foundBrands = assetBrandMapper.selectByNodeIds(tenantId, brandIds);
        for (AssetBrandEntity b : foundBrands) {
            if (b.getStatus() != null && b.getStatus() == AssetBrandEntity.STATUS_ACTIVE) {
                brands.put(b.getNodeId(), b);
            }
        }
        if (brands.isEmpty()) {
            return unresolved(query, "别名命中的品牌锚点不存在或已停用");
        }
        List<Long> activeIds = new ArrayList<>(brands.keySet());
        List<AssetNodeEntity> nodes = assetNodeMapper.selectByIds(tenantId, activeIds);
        PermissionTreeGuard.GrantSnapshot snapshot = permissionTreeGuard.loadSnapshot(principal);
        Map<Long, AssetNodeEntity> nodeMap = new HashMap<>();
        for (AssetNodeEntity node : nodes) {
            if (snapshot.canAccess(node, PermBit.DISCOVER_L0_L1)) {
                nodeMap.put(node.getId(), node);
            }
        }
        if (nodeMap.isEmpty()) {
            return unresolved(query, "别名命中的品牌对当前身份不可见");
        }
        Map<Long, AssetBrandProfileEntity> profiles = new HashMap<>();
        for (AssetBrandProfileEntity p : assetBrandMapper.selectProfilesByNodeIds(tenantId,
                new ArrayList<>(nodeMap.keySet()))) {
            profiles.put(p.getNodeId(), p);
        }
        Map<Long, String> titleMap = loadTitleMap(tenantId, nodeMap);

        List<BrandDtos.CandidateBrand> candidates = new ArrayList<>();
        for (AssetBrandEntity brand : brands.values()) {
            AssetNodeEntity node = nodeMap.get(brand.getNodeId());
            if (node == null) {
                continue;
            }
            AliasMatch match = byBrand.get(brand.getNodeId());
            AssetBrandProfileEntity profile = profiles.get(brand.getNodeId());
            String card = profile == null || profile.getCardText() == null ? "" : profile.getCardText();
            String type = aliasTypeName(match.alias.getAliasType());
            double weight = match.alias.getWeight() == null ? 0 : match.alias.getWeight().doubleValue();
            String why = (match.exact ? "别名全等命中「" : "别名子串命中「")
                    + match.alias.getDisplayAlias() + "」(" + type + ", weight=" + round2(weight) + ")";
            candidates.add(new BrandDtos.CandidateBrand(
                    brand.getNodeId(),
                    brand.getCanonicalName(),
                    titlePath(node.getMaterializedPath(), titleMap),
                    card,
                    round4(match.score),
                    true,
                    why
            ));
        }
        candidates.sort(Comparator.comparingDouble(BrandDtos.CandidateBrand::score).reversed()
                .thenComparingLong(BrandDtos.CandidateBrand::nodeId));
        if (candidates.isEmpty()) {
            return unresolved(query, "没有可返回的候选品牌");
        }

        double topScore = candidates.get(0).score();
        double secondScore = candidates.size() > 1 ? candidates.get(1).score() : 0.0;
        AliasMatch topMatch = byBrand.get(candidates.get(0).nodeId());
        boolean unique = candidates.size() == 1;
        boolean manualExactLock = topMatch != null && topMatch.exact
                && topMatch.alias.getAliasType() != null
                && topMatch.alias.getAliasType() == AssetAliasEntity.TYPE_MANUAL
                && topMatch.alias.getWeight() != null
                && topMatch.alias.getWeight().doubleValue() >= 0.99
                && (unique || topScore - secondScore >= 0.30);

        AssetBrandEntity lockedBrand = brands.get(candidates.get(0).nodeId());
        if (unique || manualExactLock) {
            String scope = "asset://brand/" + lockedBrand.getNodeId();
            String evidenceDetail = candidates.get(0).why();
            String next = "wiki_search_assets(scope=" + scope + ", query=...)";
            return new BrandDtos.IdentifyResponse(
                    "LOCKED",
                    scope,
                    lockedBrand.getNodeId(),
                    lockedBrand.getCanonicalName(),
                    candidates.get(0).card(),
                    round4(Math.min(0.99, topScore)),
                    List.of(new BrandDtos.Evidence("alias", evidenceDetail, round4(topScore))),
                    List.of(),
                    next
            );
        }

        List<BrandDtos.CandidateBrand> limited = candidates.size() > topK
                ? new ArrayList<>(candidates.subList(0, topK)) : candidates;
        return new BrandDtos.IdentifyResponse(
                "AMBIGUOUS",
                "",
                0L,
                "",
                "",
                round4(Math.min(0.99, topScore)),
                List.of(new BrandDtos.Evidence("alias",
                        "命中 " + candidates.size() + " 个品牌，最高分与次高分差 " + round4(topScore - secondScore),
                        round4(topScore))),
                limited,
                "confirm_one_of_candidates"
        );
    }

    private BrandDtos.IdentifyResponse unresolved(String query, String reason) {
        return new BrandDtos.IdentifyResponse(
                "UNRESOLVED",
                "",
                0L,
                "",
                "",
                0.0,
                List.of(new BrandDtos.Evidence("alias", reason, 0.0)),
                List.of(),
                "wiki_search_assets(scope=asset://tenant, query=...)"
        );
    }

    private Map<Long, String> loadTitleMap(long tenantId, Map<Long, AssetNodeEntity> brandNodes) {
        Set<Long> ids = new LinkedHashSet<>();
        for (AssetNodeEntity node : brandNodes.values()) {
            ids.addAll(parsePathIds(node.getMaterializedPath()));
        }
        Map<Long, String> titleMap = new HashMap<>();
        if (ids.isEmpty()) {
            return titleMap;
        }
        for (List<Long> part : BatchUtils.partition(new ArrayList<>(ids), 1000)) {
            for (AssetNodeEntity node : assetNodeMapper.selectByIds(tenantId, part)) {
                titleMap.put(node.getId(), node.getTitle());
            }
        }
        return titleMap;
    }

    private List<Long> parsePathIds(String path) {
        List<Long> ids = new ArrayList<>();
        if (path == null) {
            return ids;
        }
        for (String part : path.split("/")) {
            if (part.isBlank()) {
                continue;
            }
            try {
                ids.add(Long.parseLong(part));
            } catch (NumberFormatException ignored) {
                // 忽略非数字路径段
            }
        }
        return ids;
    }

    private String titlePath(String materializedPath, Map<Long, String> titleMap) {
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
                String title = titleMap.get(id);
                parts.add(title == null || title.isBlank() ? "#" + id : title);
            } catch (NumberFormatException ignored) {
                // 忽略非数字路径段
            }
        }
        return String.join(" / ", parts);
    }

    private String aliasTypeName(Integer type) {
        if (type == null) {
            return "MANUAL";
        }
        return switch (type) {
            case AssetAliasEntity.TYPE_SEED -> "SEED";
            case AssetAliasEntity.TYPE_LLM -> "LLM";
            case AssetAliasEntity.TYPE_MINED -> "MINED";
            default -> "MANUAL";
        };
    }

    private String round2(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private record AliasMatch(AssetAliasEntity alias, double score, boolean exact) {
    }
}

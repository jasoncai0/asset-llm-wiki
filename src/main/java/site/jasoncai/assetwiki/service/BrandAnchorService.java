package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetAliasEntity;
import site.jasoncai.assetwiki.domain.AssetBrandEntity;
import site.jasoncai.assetwiki.domain.AssetBrandProfileEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.mapper.AssetAliasMapper;
import site.jasoncai.assetwiki.mapper.AssetBrandMapper;
import site.jasoncai.assetwiki.mapper.AssetEmbeddingMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 品牌锚点的登记、别名维护与节点到品牌的归属解析。
 * 锚点只是 asset_brand 中的一行，不复制、不移动资产树；节点软删除后由索引任务清理。
 */
@Service
public class BrandAnchorService {

    private static final int CARD_TOKEN_BUDGET = 90;

    private final AssetNodeMapper assetNodeMapper;
    private final AssetBrandMapper assetBrandMapper;
    private final AssetAliasMapper assetAliasMapper;
    private final AssetEmbeddingMapper assetEmbeddingMapper;
    private final LocalEmbeddingService localEmbeddingService;
    private final TenantAliasAutomatonCache aliasAutomatonCache;
    private final PermissionTreeGuard permissionTreeGuard;

    public BrandAnchorService(AssetNodeMapper assetNodeMapper,
                              AssetBrandMapper assetBrandMapper,
                              AssetAliasMapper assetAliasMapper,
                              AssetEmbeddingMapper assetEmbeddingMapper,
                              LocalEmbeddingService localEmbeddingService,
                              TenantAliasAutomatonCache aliasAutomatonCache,
                              PermissionTreeGuard permissionTreeGuard) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetBrandMapper = assetBrandMapper;
        this.assetAliasMapper = assetAliasMapper;
        this.assetEmbeddingMapper = assetEmbeddingMapper;
        this.localEmbeddingService = localEmbeddingService;
        this.aliasAutomatonCache = aliasAutomatonCache;
        this.permissionTreeGuard = permissionTreeGuard;
    }

    @Transactional(rollbackFor = Exception.class)
    public BrandDtos.BrandView register(PrincipalContext.AuthPrincipal principal, BrandDtos.RegisterBrandRequest req) {
        long tenantId = principal.tenantId();
        AssetNodeEntity node = assetNodeMapper.selectById(tenantId, req.nodeId());
        if (node == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "品牌锚点节点不存在");
        }
        PermissionTreeGuard.GrantSnapshot snapshot = permissionTreeGuard.loadSnapshot(principal);
        snapshot.requireAccess(node, PermBit.ADMIN_LINT);

        AssetBrandEntity existing = assetBrandMapper.selectByNode(tenantId, req.nodeId());
        if (existing != null) {
            return toView(tenantId, existing, null);
        }

        long parentBrandNodeId = req.parentBrandNodeId() == null ? 0L : req.parentBrandNodeId();
        if (parentBrandNodeId > 0) {
            if (parentBrandNodeId == node.getId()) {
                throw new BizException(ErrorCode.BAD_REQUEST, "品牌不能以自身为父品牌");
            }
            AssetBrandEntity parent = assetBrandMapper.selectByNode(tenantId, parentBrandNodeId);
            if (parent == null) {
                throw new BizException(ErrorCode.BAD_REQUEST, "父品牌锚点不存在");
            }
            requireNoCycle(tenantId, parent, node.getId());
        }

        String normalizedName = AliasNormalizer.normalize(req.canonicalName());
        if (normalizedName.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "品牌标准名规范化后为空");
        }

        String actor = "user:" + principal.userId();
        AssetBrandEntity brand = new AssetBrandEntity();
        brand.setNodeId(node.getId());
        brand.setTenantId(tenantId);
        brand.setCanonicalName(req.canonicalName().trim());
        brand.setParentBrandNodeId(parentBrandNodeId);
        brand.setNormalizedName(normalizedName);
        brand.setSource(req.source() != null ? req.source() : 1);
        brand.setStatus(req.status() != null && req.status() == 0 ? AssetBrandEntity.STATUS_PAUSED : AssetBrandEntity.STATUS_ACTIVE);
        brand.setCreatedBy(actor);
        brand.setUpdatedBy(actor);
        assetBrandMapper.insertBrand(brand);

        List<AssetAliasEntity> aliases = new ArrayList<>();
        addAliasEntity(aliases, tenantId, node.getId(), req.canonicalName(), req.canonicalName(),
                AssetAliasEntity.TYPE_SEED, 0.95, actor);
        addAliasEntity(aliases, tenantId, node.getId(), node.getTitle(), node.getTitle(),
                AssetAliasEntity.TYPE_SEED, 0.90, actor);
        addAliasEntity(aliases, tenantId, node.getId(), node.getSlug(), node.getSlug(),
                AssetAliasEntity.TYPE_SEED, 0.75, actor);
        if (req.aliases() != null) {
            for (String alias : req.aliases()) {
                addAliasEntity(aliases, tenantId, node.getId(), alias, alias,
                        AssetAliasEntity.TYPE_MANUAL, 1.00, actor);
            }
        }
        if (!aliases.isEmpty()) {
            assetAliasMapper.batchInsertIgnore(aliases);
        }

        String card = (req.cardText() != null && !req.cardText().isBlank())
                ? truncateCard(req.cardText().trim())
                : buildCard(node, req.canonicalName(), req.aliases());
        String cardHash = sha256(card);
        float[] cardVec = localEmbeddingService.embed(card);
        AssetBrandProfileEntity profile = new AssetBrandProfileEntity();
        profile.setNodeId(node.getId());
        profile.setTenantId(tenantId);
        profile.setCardText(card);
        profile.setCardTokenEstimate(BatchUtils.estimateTokens(card));
        profile.setSourceHash(cardHash);
        profile.setEmbeddingModel(LocalEmbeddingService.MODEL_NAME);
        profile.setEmbeddingDim(LocalEmbeddingService.DIM);
        profile.setEmbeddedHash(cardHash);
        profile.setProfileVersion(1);
        profile.setCreatedBy(actor);
        profile.setUpdatedBy(actor);
        assetBrandMapper.upsertProfile(profile);

        assetEmbeddingMapper.upsertEmbedding(
                tenantId, node.getId(), 1, LocalEmbeddingService.MODEL_NAME,
                LocalEmbeddingService.DIM, localEmbeddingService.toBytes(cardVec), cardHash);
        aliasAutomatonCache.invalidateTenantAfterCommit(tenantId);

        return toView(tenantId, brand, profile);
    }

    @Transactional(rollbackFor = Exception.class)
    public BrandDtos.BrandView addAlias(PrincipalContext.AuthPrincipal principal, long brandNodeId, BrandDtos.AddAliasRequest req) {
        long tenantId = principal.tenantId();
        AssetNodeEntity node = assetNodeMapper.selectById(tenantId, brandNodeId);
        if (node == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "品牌锚点不存在");
        }
        PermissionTreeGuard.GrantSnapshot snapshot = permissionTreeGuard.loadSnapshot(principal);
        snapshot.requireAccess(node, PermBit.ADMIN_LINT);
        AssetBrandEntity brand = assetBrandMapper.selectByNode(tenantId, brandNodeId);
        if (brand == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "品牌锚点未登记");
        }
        int type = parseAliasType(req.aliasType());
        double defaultWeight = type == AssetAliasEntity.TYPE_MANUAL ? 1.0
                : type == AssetAliasEntity.TYPE_SEED ? 0.9 : type == AssetAliasEntity.TYPE_LLM ? 0.6 : 0.8;
        double weight = req.weight() == null ? defaultWeight : req.weight();
        if (weight <= 0 || weight > 1.0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "别名词权重必须在 (0, 1] 内");
        }
        List<AssetAliasEntity> aliases = new ArrayList<>();
        addAliasEntity(aliases, tenantId, brandNodeId, req.alias(), req.alias(), type, weight,
                "user:" + principal.userId());
        if (aliases.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "别名规范化后为空");
        }
        assetAliasMapper.batchInsertIgnore(aliases);
        aliasAutomatonCache.invalidateTenantAfterCommit(tenantId);
        return toView(tenantId, brand, null);
    }

    public List<BrandDtos.BrandView> list(PrincipalContext.AuthPrincipal principal) {
        long tenantId = principal.tenantId();
        List<AssetBrandEntity> brands = assetBrandMapper.selectByTenant(tenantId);
        if (brands.isEmpty()) {
            return List.of();
        }
        List<Long> nodeIds = brands.stream().map(AssetBrandEntity::getNodeId).toList();
        List<AssetBrandEntity> active = brands.stream()
                .filter(b -> b.getStatus() != null && b.getStatus() == AssetBrandEntity.STATUS_ACTIVE)
                .toList();
        List<Long> activeIds = active.stream().map(AssetBrandEntity::getNodeId).toList();
        Map<Long, List<AssetAliasEntity>> aliasMap = new HashMap<>();
        Map<Long, AssetBrandProfileEntity> profileMap = new HashMap<>();
        if (!activeIds.isEmpty()) {
            for (AssetAliasEntity a : assetAliasMapper.selectActiveByNodes(tenantId, activeIds, AssetAliasEntity.TARGET_BRAND)) {
                aliasMap.computeIfAbsent(a.getNodeId(), k -> new ArrayList<>()).add(a);
            }
            for (AssetBrandProfileEntity p : assetBrandMapper.selectProfilesByNodeIds(tenantId, activeIds)) {
                profileMap.put(p.getNodeId(), p);
            }
        }
        PermissionTreeGuard.GrantSnapshot snapshot = permissionTreeGuard.loadSnapshot(principal);
        List<AssetNodeEntity> nodes = assetNodeMapper.selectByIds(tenantId, nodeIds);
        Map<Long, AssetNodeEntity> nodeMap = new HashMap<>();
        for (AssetNodeEntity n : nodes) {
            nodeMap.put(n.getId(), n);
        }
        List<BrandDtos.BrandView> result = new ArrayList<>();
        for (AssetBrandEntity b : active) {
            AssetNodeEntity node = nodeMap.get(b.getNodeId());
            if (node == null || !snapshot.canAccess(node, PermBit.DISCOVER_L0_L1)) {
                continue;
            }
            AssetBrandProfileEntity profile = profileMap.get(b.getNodeId());
            List<BrandDtos.BrandAliasView> aliasViews = aliasMap.getOrDefault(b.getNodeId(), List.of()).stream()
                    .map(a -> new BrandDtos.BrandAliasView(a.getId(), a.getDisplayAlias(), a.getNormalizedAlias(),
                            aliasTypeName(a.getAliasType()), a.getWeight() == null ? 0 : a.getWeight().doubleValue(),
                            a.getStatus() == null ? 0 : a.getStatus()))
                    .toList();
            result.add(new BrandDtos.BrandView(b.getNodeId(), b.getTenantId(), b.getCanonicalName(),
                    b.getNormalizedName(), b.getParentBrandNodeId() == null ? 0 : b.getParentBrandNodeId(),
                    b.getStatus(), profile == null ? "" : profile.getCardText(),
                    profile == null || profile.getCardTokenEstimate() == null ? 0 : profile.getCardTokenEstimate(),
                    aliasViews));
        }
        return result;
    }

    /** 资产节点归属到路径上最近的品牌锚点；资产本身若是锚点，返回 0。 */
    public long resolveOwningBrand(AssetNodeEntity node) {
        if (node == null || node.getTenantId() == null) {
            return 0L;
        }
        return resolveOwningBrands(List.of(node)).getOrDefault(node.getId(), 0L);
    }

    /**
     * 批量解析节点到最近品牌锚点：一次收集路径节点，再按 1000 条分片查询，查询次数不随节点数线性增长。
     */
    public Map<Long, Long> resolveOwningBrands(List<AssetNodeEntity> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return Map.of();
        }
        long tenantId = nodes.get(0).getTenantId();
        Set<Long> allPathIds = new LinkedHashSet<>();
        for (AssetNodeEntity node : nodes) {
            if (node != null && node.getTenantId() != null && node.getTenantId() == tenantId) {
                allPathIds.addAll(parsePathIds(node.getMaterializedPath()));
            }
        }
        if (allPathIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, AssetBrandEntity> anchors = new HashMap<>();
        for (List<Long> part : BatchUtils.partition(new ArrayList<>(allPathIds), 1000)) {
            for (AssetBrandEntity b : assetBrandMapper.selectByNodeIds(tenantId, part)) {
                if (b.getStatus() != null && b.getStatus() == AssetBrandEntity.STATUS_ACTIVE) {
                    anchors.put(b.getNodeId(), b);
                }
            }
        }
        Map<Long, Long> result = new HashMap<>();
        for (AssetNodeEntity node : nodes) {
            if (node == null || node.getId() == null) {
                continue;
            }
            List<Long> pathIds = parsePathIds(node.getMaterializedPath());
            long owner = 0L;
            for (int i = pathIds.size() - 1; i >= 0; i--) {
                long id = pathIds.get(i);
                if (id != node.getId() && anchors.containsKey(id)) {
                    owner = id;
                    break;
                }
            }
            result.put(node.getId(), owner);
        }
        return result;
    }

    private void requireNoCycle(long tenantId, AssetBrandEntity parent, long selfNodeId) {
        AssetBrandEntity cursor = parent;
        int guard = 0;
        while (cursor != null && cursor.getParentBrandNodeId() != null && cursor.getParentBrandNodeId() > 0 && guard++ < 64) {
            if (cursor.getParentBrandNodeId() == selfNodeId) {
                throw new BizException(ErrorCode.BAD_REQUEST, "父品牌链形成环");
            }
            cursor = assetBrandMapper.selectByNode(tenantId, cursor.getParentBrandNodeId());
        }
    }

    private BrandDtos.BrandView toView(long tenantId, AssetBrandEntity brand, AssetBrandProfileEntity providedProfile) {
        AssetBrandProfileEntity profile = providedProfile != null ? providedProfile : assetBrandMapper.selectProfile(tenantId, brand.getNodeId());
        List<BrandDtos.BrandAliasView> aliasViews = assetAliasMapper
                .selectByNode(tenantId, brand.getNodeId(), AssetAliasEntity.TARGET_BRAND).stream()
                .map(a -> new BrandDtos.BrandAliasView(a.getId(), a.getDisplayAlias(), a.getNormalizedAlias(),
                        aliasTypeName(a.getAliasType()), a.getWeight() == null ? 0 : a.getWeight().doubleValue(),
                        a.getStatus() == null ? 0 : a.getStatus()))
                .toList();
        return new BrandDtos.BrandView(brand.getNodeId(), brand.getTenantId(), brand.getCanonicalName(),
                brand.getNormalizedName(), brand.getParentBrandNodeId() == null ? 0 : brand.getParentBrandNodeId(),
                brand.getStatus() == null ? 0 : brand.getStatus(),
                profile == null ? "" : profile.getCardText(),
                profile == null || profile.getCardTokenEstimate() == null ? 0 : profile.getCardTokenEstimate(),
                aliasViews);
    }

    private void addAliasEntity(List<AssetAliasEntity> out, long tenantId, long nodeId, String display, String raw,
                                int type, double weight, String actor) {
        String normalized = AliasNormalizer.normalize(raw);
        if (display == null || display.isBlank() || normalized.isEmpty()) {
            return;
        }
        AssetAliasEntity a = new AssetAliasEntity();
        a.setTenantId(tenantId);
        a.setNodeId(nodeId);
        a.setTargetKind(AssetAliasEntity.TARGET_BRAND);
        a.setNormalizedAlias(normalized);
        a.setDisplayAlias(display.trim());
        a.setAliasType(type);
        a.setWeight(BigDecimal.valueOf(weight));
        a.setStatus(AssetAliasEntity.STATUS_ACTIVE);
        a.setCreatedBy(actor);
        a.setUpdatedBy(actor);
        out.add(a);
    }

    private String buildCard(AssetNodeEntity node, String canonicalName, List<String> aliases) {
        Set<String> names = new LinkedHashSet<>();
        if (aliases != null) {
            for (String a : aliases) {
                if (a != null && !a.isBlank()) {
                    names.add(a.trim());
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("[品牌] ").append(canonicalName.trim());
        if (!names.isEmpty()) {
            sb.append("\n[别名] ").append(String.join("、", names));
        }
        if (node.getL0Summary() != null && !node.getL0Summary().isBlank()) {
            sb.append("\n[说明] ").append(node.getL0Summary().trim());
        }
        return truncateCard(sb.toString());
    }

    private String truncateCard(String text) {
        String max1024 = text.length() > 1024 ? text.substring(0, 1024) : text;
        while (BatchUtils.estimateTokens(max1024) > CARD_TOKEN_BUDGET && max1024.length() > 8) {
            max1024 = max1024.substring(0, max1024.length() - 8);
        }
        return max1024;
    }

    private int parseAliasType(String type) {
        if (type == null || type.isBlank()) {
            return AssetAliasEntity.TYPE_MANUAL;
        }
        return switch (type.trim().toUpperCase()) {
            case "SEED" -> AssetAliasEntity.TYPE_SEED;
            case "LLM" -> AssetAliasEntity.TYPE_LLM;
            case "MINED" -> AssetAliasEntity.TYPE_MINED;
            default -> AssetAliasEntity.TYPE_MANUAL;
        };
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
            }
        }
        return ids;
    }

    private String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}

package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLogEntity;
import site.jasoncai.assetwiki.domain.AuthorityTier;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.FreshnessStatus;
import site.jasoncai.assetwiki.domain.LinkType;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.AntiRotDtos;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLogMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * 节点生命周期治理服务：人工复核（Verify）、草稿产物晋升（Promote）与有效期/权威层配置。
 */
@Service
public class NodeLifecycleService {

    private final AssetNodeMapper assetNodeMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetLintIssueMapper assetLintIssueMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final PermissionTreeGuard permissionTreeGuard;
    private final L0CatalogCache l0CatalogCache;

    public NodeLifecycleService(AssetNodeMapper assetNodeMapper,
                                AssetWikiLinkMapper assetWikiLinkMapper,
                                AssetLintIssueMapper assetLintIssueMapper,
                                AssetWikiLogMapper assetWikiLogMapper,
                                PermissionTreeGuard permissionTreeGuard,
                                L0CatalogCache l0CatalogCache) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetLintIssueMapper = assetLintIssueMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.permissionTreeGuard = permissionTreeGuard;
        this.l0CatalogCache = l0CatalogCache;
    }

    /**
     * 人工复核确认：刷新 last_verified_at 与 next_review_at，可选延长 valid_until，恢复 FRESH 状态。
     */
    @Transactional(rollbackFor = Exception.class)
    public AntiRotDtos.NodeLifecycleView verifyNode(long nodeId, AntiRotDtos.VerifyNodeRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);
        AssetNodeEntity node = assetNodeMapper.selectById(tenantId, nodeId);
        grants.requireAccess(node, PermBit.WRITE_INGEST);

        if (node.getFreshnessStatus() != null && node.getFreshnessStatus() == FreshnessStatus.SUPERSEDED.getCode()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "已被新版替代的归档节点不能直接复核激活");
        }
        if (node.getCompileStatus() != null && node.getCompileStatus() == CompileStatus.CONFLICT_DETECTED.getCode()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "节点仍处于冲突态，请先通过解冲突工作台消解冲突");
        }

        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime targetValidUntil = (req != null && req.extendValidUntil() != null)
                ? req.extendValidUntil()
                : node.getValidUntil();
        if (targetValidUntil != null && targetValidUntil.isBefore(nowUtc)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "复核失败：有效期 validUntil 已过期，请同时传入新的 extendValidUntil");
        }

        int intervalDays = (req != null && req.reviewIntervalDays() != null)
                ? req.reviewIntervalDays()
                : (node.getReviewIntervalDays() != null ? node.getReviewIntervalDays() : 90);
        LocalDateTime nextReviewAt = intervalDays > 0 ? nowUtc.plusDays(intervalDays) : null;
        int expectedVer = (req != null && req.expectedVersion() != null) ? req.expectedVersion() : node.getVersion();

        int updated = assetNodeMapper.updateVerifyWithVersion(
                tenantId, nodeId, FreshnessStatus.FRESH.getCode(), targetValidUntil,
                nowUtc, nextReviewAt, "user:" + principal.userId(), expectedVer);
        if (updated == 0) {
            throw new BizException(ErrorCode.CONFLICT_VERSION);
        }

        assetLintIssueMapper.resolveOpenByPrimaryNode(tenantId, nodeId, "user:" + principal.userId());
        String note = (req != null && req.note() != null && !req.note().isBlank()) ? "（" + req.note().trim() + "）" : "";
        appendLog(tenantId, nodeId, 5, "user:" + principal.userId(),
                "人工复核确认《" + node.getTitle() + "》恢复 FRESH" + note);
        l0CatalogCache.invalidateTenantAfterCommit(tenantId);

        return toView(assetNodeMapper.selectById(tenantId, nodeId));
    }

    /**
     * 产物晋升：校验节点为隔离草稿、编译正常、新鲜且 1 跳上游全部健康后，晋升为 VERIFIED_DERIVED。
     */
    @Transactional(rollbackFor = Exception.class)
    public AntiRotDtos.NodeLifecycleView promoteArtifact(long nodeId) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);
        AssetNodeEntity node = assetNodeMapper.selectById(tenantId, nodeId);
        grants.requireAccess(node, PermBit.WRITE_INGEST);

        if (node.getCompileStatus() == null || node.getCompileStatus() != CompileStatus.ACTIVE_VERIFIED.getCode()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "仅 ACTIVE_VERIFIED 状态的节点可晋升");
        }
        if (node.getFreshnessStatus() != null && node.getFreshnessStatus() != FreshnessStatus.FRESH.getCode()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "仅 FRESH 新鲜状态的节点可晋升，请先复核或解封");
        }

        // 批量校验 1 跳上游依赖健康度（2 条固定 SQL，零 N+1）
        List<AssetWikiLinkEntity> links = assetWikiLinkMapper.selectBidirectionalByNodeIds(tenantId, List.of(nodeId), 100);
        List<Long> upstreamIds = new ArrayList<>();
        for (AssetWikiLinkEntity l : links) {
            if (l.getSourceNodeId().equals(nodeId)
                    && (l.getLinkType() == LinkType.DERIVED_FROM.getCode() || l.getLinkType() == LinkType.REFERENCES.getCode())) {
                upstreamIds.add(l.getTargetNodeId());
            }
        }
        if (!upstreamIds.isEmpty()) {
            List<AssetNodeEntity> upstreams = assetNodeMapper.selectByIds(tenantId, upstreamIds);
            for (AssetNodeEntity up : upstreams) {
                int cs = up.getCompileStatus() != null ? up.getCompileStatus() : CompileStatus.ACTIVE_VERIFIED.getCode();
                int fs = up.getFreshnessStatus() != null ? up.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
                if (cs == CompileStatus.CONFLICT_DETECTED.getCode()
                        || fs == FreshnessStatus.EXPIRED.getCode()
                        || fs == FreshnessStatus.QUARANTINED.getCode()) {
                    throw new BizException(ErrorCode.UPSTREAM_UNHEALTHY,
                            "晋升被拦截：上游节点《" + up.getTitle() + "》(" + up.getSlug() + ") 当前不健康");
                }
            }
        }

        int updated = assetNodeMapper.updateAuthorityTierWithVersion(
                tenantId, nodeId, AuthorityTier.VERIFIED_DERIVED.getCode(),
                "user:" + principal.userId(), node.getVersion());
        if (updated == 0) {
            throw new BizException(ErrorCode.CONFLICT_VERSION);
        }

        appendLog(tenantId, nodeId, 5, "user:" + principal.userId(),
                "晋升资产《" + node.getTitle() + "》权威层级至 VERIFIED_DERIVED");
        l0CatalogCache.invalidateTenantAfterCommit(tenantId);

        return toView(assetNodeMapper.selectById(tenantId, nodeId));
    }

    /**
     * 更新节点的时效契约与权威分层配置。
     */
    @Transactional(rollbackFor = Exception.class)
    public AntiRotDtos.NodeLifecycleView updateLifecycle(long nodeId, AntiRotDtos.UpdateLifecycleRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);
        AssetNodeEntity node = assetNodeMapper.selectById(tenantId, nodeId);
        grants.requireAccess(node, PermBit.WRITE_INGEST);

        int tier = req.authorityTier() != null
                ? req.authorityTier()
                : (node.getAuthorityTier() != null ? node.getAuthorityTier() : AuthorityTier.VERIFIED_DERIVED.getCode());
        int reviewDays = req.reviewIntervalDays() != null
                ? req.reviewIntervalDays()
                : (node.getReviewIntervalDays() != null ? node.getReviewIntervalDays() : 90);
        LocalDateTime validFrom = req.validFrom() != null ? req.validFrom() : node.getValidFrom();
        LocalDateTime validUntil = req.validUntil() != null ? req.validUntil() : node.getValidUntil();
        LocalDateTime baseTime = node.getLastVerifiedAt() != null
                ? node.getLastVerifiedAt()
                : LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime nextReviewAt = reviewDays > 0 ? baseTime.plusDays(reviewDays) : null;
        int expectedVer = req.expectedVersion() != null ? req.expectedVersion() : node.getVersion();

        int updated = assetNodeMapper.updateLifecycleWithVersion(
                tenantId, nodeId, tier, validFrom, validUntil, reviewDays, nextReviewAt,
                "user:" + principal.userId(), expectedVer);
        if (updated == 0) {
            throw new BizException(ErrorCode.CONFLICT_VERSION);
        }

        appendLog(tenantId, nodeId, 5, "user:" + principal.userId(),
                "更新资产《" + node.getTitle() + "》生命周期契约（authorityTier=" + tier + ", reviewDays=" + reviewDays + "）");
        l0CatalogCache.invalidateTenantAfterCommit(tenantId);

        return toView(assetNodeMapper.selectById(tenantId, nodeId));
    }

    private void appendLog(long tenantId, long nodeId, int actionType, String actor, String summary) {
        AssetWikiLogEntity logEntity = new AssetWikiLogEntity();
        logEntity.setTenantId(tenantId);
        logEntity.setNodeId(nodeId);
        logEntity.setActionType(actionType);
        logEntity.setActor(actor);
        logEntity.setSummary(summary.length() > 500 ? summary.substring(0, 500) : summary);
        assetWikiLogMapper.insertLog(logEntity);
    }

    public static AntiRotDtos.NodeLifecycleView toView(AssetNodeEntity n) {
        AuthorityTier tier = AuthorityTier.fromCode(n.getAuthorityTier());
        FreshnessStatus fs = FreshnessStatus.fromCode(n.getFreshnessStatus());
        CompileStatus cs = CompileStatus.fromCode(n.getCompileStatus() != null ? n.getCompileStatus() : 2);
        return new AntiRotDtos.NodeLifecycleView(
                n.getId(),
                n.getSlug(),
                n.getTitle(),
                cs.getNameCode(),
                tier.getNameCode(),
                tier.getLabel(),
                fs.getNameCode(),
                fs.getLabel(),
                n.getSupersededByNodeId() != null ? n.getSupersededByNodeId() : 0L,
                n.getValidFrom(),
                n.getValidUntil(),
                n.getReviewIntervalDays() != null ? n.getReviewIntervalDays() : 90,
                n.getLastVerifiedAt(),
                n.getNextReviewAt(),
                n.getVersion() != null ? n.getVersion() : 1
        );
    }
}

package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Component;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AuthorityTier;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.FreshnessPolicy;
import site.jasoncai.assetwiki.domain.FreshnessStatus;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 防线 4：在线消费侧腐化防火墙。
 * 统一封装 STRICT_FRESH / WARN_STALE / INCLUDE_ALL 三档过滤、权威加权、陈旧降权与告警文案生成。
 */
@Component
public class FreshnessFirewall {

    public boolean isEffectivelyExpired(AssetNodeEntity node, LocalDateTime nowUtc) {
        if (node == null) {
            return false;
        }
        int fs = node.getFreshnessStatus() != null ? node.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
        if (fs == FreshnessStatus.EXPIRED.getCode()) {
            return true;
        }
        return node.getValidUntil() != null && node.getValidUntil().isBefore(nowUtc);
    }

    public boolean isAllowed(AssetNodeEntity node, FreshnessPolicy policy) {
        if (node == null) {
            return false;
        }
        if (policy == FreshnessPolicy.INCLUDE_ALL) {
            return true;
        }
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        int fs = node.getFreshnessStatus() != null ? node.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
        int cs = node.getCompileStatus() != null ? node.getCompileStatus() : CompileStatus.ACTIVE_VERIFIED.getCode();
        int tier = node.getAuthorityTier() != null ? node.getAuthorityTier() : AuthorityTier.VERIFIED_DERIVED.getCode();

        // 已替代或已隔离节点在 STRICT_FRESH 与 WARN_STALE 下均硬过滤
        if (fs == FreshnessStatus.SUPERSEDED.getCode()
                || fs == FreshnessStatus.QUARANTINED.getCode()
                || tier == AuthorityTier.SUPERSEDED_ARCHIVE.getCode()) {
            return false;
        }
        if (policy == FreshnessPolicy.STRICT_FRESH) {
            if (isEffectivelyExpired(node, nowUtc)) {
                return false;
            }
            return cs != CompileStatus.CONFLICT_DETECTED.getCode();
        }
        return true;
    }

    /**
     * 计算权威度与新鲜度的综合乘数：
     * - CANONICAL 加权 1.15，DRAFT_ARTIFACT 降权 0.70；
     * - STALE 降权 0.50，CONFLICT 降权 0.30，EXPIRED 降权 0.20，DUE_FOR_REVIEW 降权 0.80。
     */
    public double scoreMultiplier(AssetNodeEntity node) {
        double m = 1.0;
        int tier = node.getAuthorityTier() != null ? node.getAuthorityTier() : AuthorityTier.VERIFIED_DERIVED.getCode();
        if (tier == AuthorityTier.CANONICAL.getCode()) {
            m *= 1.15;
        } else if (tier == AuthorityTier.DRAFT_ARTIFACT.getCode()) {
            m *= 0.70;
        } else if (tier == AuthorityTier.SUPERSEDED_ARCHIVE.getCode()) {
            m *= 0.15;
        }

        int cs = node.getCompileStatus() != null ? node.getCompileStatus() : CompileStatus.ACTIVE_VERIFIED.getCode();
        if (cs == CompileStatus.STALE.getCode()) {
            m *= 0.50;
        } else if (cs == CompileStatus.CONFLICT_DETECTED.getCode()) {
            m *= 0.30;
        }

        int fs = node.getFreshnessStatus() != null ? node.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
        if (fs == FreshnessStatus.EXPIRED.getCode() || isEffectivelyExpired(node, LocalDateTime.now(ZoneOffset.UTC))) {
            m *= 0.20;
        } else if (fs == FreshnessStatus.DUE_FOR_REVIEW.getCode()) {
            m *= 0.80;
        } else if (fs == FreshnessStatus.QUARANTINED.getCode()) {
            m *= 0.10;
        }
        return m;
    }

    public String staleWarning(AssetNodeEntity node) {
        if (node == null) {
            return "";
        }
        int fs = node.getFreshnessStatus() != null ? node.getFreshnessStatus() : FreshnessStatus.FRESH.getCode();
        int cs = node.getCompileStatus() != null ? node.getCompileStatus() : CompileStatus.ACTIVE_VERIFIED.getCode();
        int tier = node.getAuthorityTier() != null ? node.getAuthorityTier() : AuthorityTier.VERIFIED_DERIVED.getCode();
        if (fs == FreshnessStatus.SUPERSEDED.getCode() && node.getSupersededByNodeId() != null && node.getSupersededByNodeId() > 0) {
            return "已被新版节点 #" + node.getSupersededByNodeId() + " 替代";
        }
        if (fs == FreshnessStatus.QUARANTINED.getCode()) {
            return "节点已处于隔离封禁态";
        }
        if (isEffectivelyExpired(node, LocalDateTime.now(ZoneOffset.UTC))) {
            return "节点已超过有效期 valid_until=" + node.getValidUntil();
        }
        if (cs == CompileStatus.CONFLICT_DETECTED.getCode()) {
            return "节点存在未消解的事实冲突";
        }
        if (cs == CompileStatus.STALE.getCode()) {
            return "上游规范已变更，节点处于 STALE 待重编态";
        }
        if (fs == FreshnessStatus.DUE_FOR_REVIEW.getCode()) {
            return "节点已到达定期复核时间，需人工确认";
        }
        if (tier == AuthorityTier.DRAFT_ARTIFACT.getCode()) {
            return "未晋升的 Agent 隔离草稿产物";
        }
        return "";
    }
}

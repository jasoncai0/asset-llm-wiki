package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Component;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetAclEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.mapper.AssetAclMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Three-layer server-side Permission Guard:
 * 1. Tenant isolation (principal.tenantId == node.tenantId)
 * 2. Resource tree inheritance via Materialized Path prefix matching
 * 3. Bitmask capability verification (L0/L1 Discover, L2/Raw Read, Write/Ingest, Admin/Lint)
 */
@Component
public class PermissionTreeGuard {

    private final AssetAclMapper assetAclMapper;

    public PermissionTreeGuard(AssetAclMapper assetAclMapper) {
        this.assetAclMapper = assetAclMapper;
    }

    public record GrantSnapshot(
            PrincipalContext.AuthPrincipal principal,
            List<AssetAclEntity> rawGrants,
            boolean fullTenantDiscover,
            List<String> discoverPathPrefixes
    ) {
        public int effectivePermMask(String nodePath) {
            if (nodePath == null || rawGrants.isEmpty()) {
                return 0;
            }
            int mask = 0;
            for (AssetAclEntity g : rawGrants) {
                String prefix = g.getGrantPathPrefix();
                if ("/".equals(prefix) || nodePath.startsWith(prefix)) {
                    mask |= (g.getPermMask() != null ? g.getPermMask() : 0);
                }
            }
            return mask;
        }

        public boolean canAccess(AssetNodeEntity node, int requiredPermBit) {
            if (node == null || node.getTenantId() != principal.tenantId()) {
                return false;
            }
            int mask = effectivePermMask(node.getMaterializedPath());
            return (mask & requiredPermBit) == requiredPermBit;
        }

        public void requireAccess(AssetNodeEntity node, int requiredPermBit) {
            if (node == null) {
                throw new BizException(ErrorCode.NOT_FOUND);
            }
            if (!canAccess(node, requiredPermBit)) {
                throw new BizException(ErrorCode.FORBIDDEN,
                        "权限不足：当前角色无权访问资产路径 " + node.getMaterializedPath() + " (所需权限位=" + requiredPermBit + ")");
            }
        }
    }

    public GrantSnapshot loadSnapshot(PrincipalContext.AuthPrincipal principal) {
        List<AssetAclEntity> grants = assetAclMapper.selectGrantsForPrincipal(
                principal.tenantId(), principal.userId(), principal.roles());

        boolean hasRootDiscover = false;
        List<String> candidates = new ArrayList<>();
        for (AssetAclEntity g : grants) {
            int mask = g.getPermMask() != null ? g.getPermMask() : 0;
            if ((mask & PermBit.DISCOVER_L0_L1) == PermBit.DISCOVER_L0_L1) {
                String prefix = g.getGrantPathPrefix();
                if ("/".equals(prefix)) {
                    hasRootDiscover = true;
                    break;
                }
                if (prefix != null && !prefix.isBlank()) {
                    candidates.add(prefix);
                }
            }
        }

        if (hasRootDiscover) {
            return new GrantSnapshot(principal, grants, true, List.of("/"));
        }

        // Deduplicate covering prefixes (e.g., if /1/2/ and /1/2/5/ exist, keep /1/2/)
        candidates.sort(Comparator.comparingInt(String::length));
        List<String> minimalPrefixes = new ArrayList<>();
        for (String p : candidates) {
            boolean covered = false;
            for (String existing : minimalPrefixes) {
                if (p.startsWith(existing)) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                minimalPrefixes.add(p);
            }
        }
        return new GrantSnapshot(principal, grants, false, minimalPrefixes);
    }
}

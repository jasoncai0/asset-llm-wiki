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
 * 服务端三层权限校验：
 * 1. 租户隔离：principal.tenantId 必须等于节点所属租户
 * 2. 资源树继承：按物化路径前缀匹配，授权覆盖整棵子树
 * 3. 能力位掩码校验：L0/L1 发现、L2/原始资料读取、写入/摄入、管理/Lint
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

        /** 生成稳定权限签名，绑定到 L0 目录缓存键，确保 ACL 变更后绝不命中旧权限下的目录快照。 */
        public String grantSignature() {
            if (rawGrants == null || rawGrants.isEmpty()) {
                return "empty";
            }
            List<String> parts = new ArrayList<>(rawGrants.size());
            for (AssetAclEntity g : rawGrants) {
                parts.add((g.getGrantPathPrefix() != null ? g.getGrantPathPrefix() : "")
                        + ":" + (g.getPermMask() != null ? g.getPermMask() : 0));
            }
            parts.sort(String::compareTo);
            return Integer.toHexString(String.join("|", parts).hashCode());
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

        // 去重有包含关系的路径前缀：已有 /1/2/ 时丢弃 /1/2/5/，避免重复计算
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

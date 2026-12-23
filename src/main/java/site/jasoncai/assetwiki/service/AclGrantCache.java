package site.jasoncai.assetwiki.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 独立短 TTL 的 ACL 权限快照缓存：
 * 与 L0 目录树缓存物理剥离（默认 TTL 15s），避免权限撤销被长 TTL 目录缓存拖延；
 * ACL 变更或租户失效时可独立即时驱逐。
 */
@Component
public class AclGrantCache {

    private final Cache<String, PermissionTreeGuard.GrantSnapshot> cache;
    private final CacheInvalidationPublisher invalidationPublisher;

    public AclGrantCache(
            CacheInvalidationPublisher invalidationPublisher,
            @Value("${asset-wiki.cache.acl-ttl-seconds:15}") long aclTtlSeconds) {
        this.invalidationPublisher = invalidationPublisher;
        this.cache = Caffeine.newBuilder()
                .maximumSize(2048)
                .expireAfterWrite(Math.max(1, aclTtlSeconds), TimeUnit.SECONDS)
                .build();
    }

    public PermissionTreeGuard.GrantSnapshot getIfPresent(long tenantId, String principalKey) {
        return cache.getIfPresent(buildKey(tenantId, principalKey));
    }

    public PermissionTreeGuard.GrantSnapshot getOrLoad(long tenantId,
                                                       String principalKey,
                                                       Function<String, PermissionTreeGuard.GrantSnapshot> loader) {
        return cache.get(buildKey(tenantId, principalKey), loader);
    }

    public void invalidateTenantAfterCommit(long tenantId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictTenantNow(tenantId);
                }
            });
        } else {
            evictTenantNow(tenantId);
        }
    }

    public void evictTenantNow(long tenantId) {
        String prefix = tenantId + ":";
        cache.asMap().keySet().removeIf(k -> k.startsWith(prefix));
        invalidationPublisher.publishTenantEviction(tenantId, "acl");
    }

    private static String buildKey(long tenantId, String principalKey) {
        return tenantId + ":" + principalKey;
    }
}

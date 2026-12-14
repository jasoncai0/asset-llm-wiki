package site.jasoncai.assetwiki.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Cache-Aside 模式的 L0 目录树缓存，三项保护措施：
 * 1. 防雪崩：每次写入按 +/- jitterSeconds 抖动 TTL
 * 2. 防击穿：Caffeine 原子 get(key, mappingFunction) 对单 key 加锁
 * 3. 防穿透：空结果缓存为非 null 的 List.of() 哨兵
 * 一致性：先写数据库，再在 TransactionSynchronization.afterCommit 中失效缓存。
 */
@Component
public class L0CatalogCache {

    public record CachedCatalogSnapshot(
            PermissionTreeGuard.GrantSnapshot grantSnapshot,
            List<AssetNodeEntity> nodes
    ) {
    }

    private final Cache<String, CachedCatalogSnapshot> cache;

    public L0CatalogCache(
            @Value("${asset-wiki.cache.l0-ttl-seconds:300}") long ttlSeconds,
            @Value("${asset-wiki.cache.l0-jitter-seconds:30}") long jitterSeconds) {
        long baseNanos = TimeUnit.SECONDS.toNanos(Math.max(30, ttlSeconds));
        long jitterRangeNanos = TimeUnit.SECONDS.toNanos(Math.max(1, jitterSeconds));

        this.cache = Caffeine.newBuilder()
                .maximumSize(1024)
                .expireAfter(new Expiry<String, CachedCatalogSnapshot>() {
                    @Override
                    public long expireAfterCreate(String key, CachedCatalogSnapshot value, long currentTime) {
                        long delta = ThreadLocalRandom.current().nextLong(-jitterRangeNanos, jitterRangeNanos + 1);
                        return Math.max(TimeUnit.SECONDS.toNanos(10), baseNanos + delta);
                    }

                    @Override
                    public long expireAfterUpdate(String key, CachedCatalogSnapshot value, long currentTime, long currentDuration) {
                        return expireAfterCreate(key, value, currentTime);
                    }

                    @Override
                    public long expireAfterRead(String key, CachedCatalogSnapshot value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    public CachedCatalogSnapshot getIfPresent(long tenantId, String principalKey) {
        return cache.getIfPresent(buildKey(tenantId, principalKey));
    }

    public CachedCatalogSnapshot getOrLoad(long tenantId,
                                           String principalKey,
                                           Function<String, CachedCatalogSnapshot> dbLoader) {
        return cache.get(buildKey(tenantId, principalKey), dbLoader);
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
    }

    private static String buildKey(long tenantId, String principalKey) {
        return tenantId + ":" + principalKey;
    }
}

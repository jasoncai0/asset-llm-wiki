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
 * Cache-Aside 模式的 L0 目录树缓存（已剥离 ACL 快照，仅缓存节点列表）：
 * 1. 防雪崩：每次写入按 +/- jitterSeconds 抖动 TTL
 * 2. 防击穿：Caffeine 原子 get(key, mappingFunction) 对单 key 加锁
 * 3. 防穿透：空结果缓存为非 null 的 List.of() 哨兵
 * 4. 缓存键包含 tenantId + principalKey + limit + grantSignature，避免分页上限混用及旧 ACL 越权命中
 * 一致性：先写数据库，再在 TransactionSynchronization.afterCommit 中失效缓存并发布多实例失效通知。
 */
@Component
public class L0CatalogCache {

    private final Cache<String, List<AssetNodeEntity>> cache;
    private final AclGrantCache aclGrantCache;
    private final TenantAliasAutomatonCache aliasAutomatonCache;
    private final CacheInvalidationPublisher invalidationPublisher;

    public L0CatalogCache(
            AclGrantCache aclGrantCache,
            TenantAliasAutomatonCache aliasAutomatonCache,
            CacheInvalidationPublisher invalidationPublisher,
            @Value("${asset-wiki.cache.l0-ttl-seconds:300}") long ttlSeconds,
            @Value("${asset-wiki.cache.l0-jitter-seconds:30}") long jitterSeconds) {
        this.aclGrantCache = aclGrantCache;
        this.aliasAutomatonCache = aliasAutomatonCache;
        this.invalidationPublisher = invalidationPublisher;
        long baseNanos = TimeUnit.SECONDS.toNanos(Math.max(30, ttlSeconds));
        long jitterRangeNanos = TimeUnit.SECONDS.toNanos(Math.max(1, jitterSeconds));

        this.cache = Caffeine.newBuilder()
                .maximumSize(1024)
                .expireAfter(new Expiry<String, List<AssetNodeEntity>>() {
                    @Override
                    public long expireAfterCreate(String key, List<AssetNodeEntity> value, long currentTime) {
                        long delta = ThreadLocalRandom.current().nextLong(-jitterRangeNanos, jitterRangeNanos + 1);
                        return Math.max(TimeUnit.SECONDS.toNanos(10), baseNanos + delta);
                    }

                    @Override
                    public long expireAfterUpdate(String key, List<AssetNodeEntity> value, long currentTime, long currentDuration) {
                        return expireAfterCreate(key, value, currentTime);
                    }

                    @Override
                    public long expireAfterRead(String key, List<AssetNodeEntity> value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    public List<AssetNodeEntity> getIfPresent(long tenantId, String principalKey, int limit, String grantSignature) {
        return cache.getIfPresent(buildKey(tenantId, principalKey, limit, grantSignature));
    }

    public List<AssetNodeEntity> getOrLoad(long tenantId,
                                           String principalKey,
                                           int limit,
                                           String grantSignature,
                                           Function<String, List<AssetNodeEntity>> dbLoader) {
        return cache.get(buildKey(tenantId, principalKey, limit, grantSignature), dbLoader);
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
        aclGrantCache.evictTenantNow(tenantId);
        aliasAutomatonCache.evictTenantNow(tenantId);
        invalidationPublisher.publishTenantEviction(tenantId, "l0_catalog");
    }

    private static String buildKey(long tenantId, String principalKey, int limit, String grantSignature) {
        return tenantId + ":" + principalKey + ":" + limit + ":" + (grantSignature != null ? grantSignature : "");
    }
}

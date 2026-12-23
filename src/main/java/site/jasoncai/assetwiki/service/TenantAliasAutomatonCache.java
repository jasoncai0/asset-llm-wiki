package site.jasoncai.assetwiki.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import site.jasoncai.assetwiki.domain.AssetAliasEntity;
import site.jasoncai.assetwiki.mapper.AssetAliasMapper;

import java.util.List;
import java.util.concurrent.TimeUnit;

/** 按租户缓存的 Aho-Corasick 品牌别名自动机；品牌登记/加别名后在 afterCommit 失效重建。 */
@Component
public class TenantAliasAutomatonCache {

    private static final int MAX_ALIASES_PER_TENANT = 5000;

    private final AssetAliasMapper assetAliasMapper;
    private final CacheInvalidationPublisher invalidationPublisher;
    private final Cache<Long, AhoCorasickAliasMatcher> cache;

    public TenantAliasAutomatonCache(AssetAliasMapper assetAliasMapper,
                                     CacheInvalidationPublisher invalidationPublisher) {
        this.assetAliasMapper = assetAliasMapper;
        this.invalidationPublisher = invalidationPublisher;
        this.cache = Caffeine.newBuilder()
                .maximumSize(512)
                .expireAfterWrite(10, TimeUnit.MINUTES)
                .build();
    }

    public AhoCorasickAliasMatcher getOrLoad(long tenantId) {
        return cache.get(tenantId, tid -> {
            List<AssetAliasEntity> aliases = assetAliasMapper.selectActiveBrandAliasesByTenant(tid, MAX_ALIASES_PER_TENANT);
            return AhoCorasickAliasMatcher.build(aliases);
        });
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
        cache.invalidate(tenantId);
        invalidationPublisher.publishTenantEviction(tenantId, "brand_alias_automaton");
    }
}

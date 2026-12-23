package site.jasoncai.assetwiki.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 默认单机缓存失效发布器；多实例部署时通过 @Primary Bean 替换为 Redis Pub/Sub 实现即可。 */
@Component
public class LocalCacheInvalidationPublisher implements CacheInvalidationPublisher {

    private static final Logger log = LoggerFactory.getLogger(LocalCacheInvalidationPublisher.class);

    @Override
    public void publishTenantEviction(long tenantId, String domain) {
        log.debug("Local cache eviction published tenantId={} domain={}", tenantId, domain);
    }
}

package site.jasoncai.assetwiki.service;

/**
 * 缓存失效广播扩展点：默认本地单机直接失效，多实例部署时可替换为 Redis Pub/Sub 或 MQ 广播实现。
 */
public interface CacheInvalidationPublisher {

    void publishTenantEviction(long tenantId, String domain);
}

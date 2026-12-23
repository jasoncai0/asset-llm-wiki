package site.jasoncai.assetwiki.domain;

/**
 * 在线检索与上下文注入的新鲜度防火墙策略。
 */
public enum FreshnessPolicy {
    /** 生产 Agent 推荐：硬过滤已过期、已替代、已隔离、冲突节点；草稿仅兜底。 */
    STRICT_FRESH,
    /** 默认兼容模式：硬过滤已替代与已隔离；陈旧/过期/冲突节点降权并附告警。 */
    WARN_STALE,
    /** 审计与历史回溯模式：返回全部状态，不做新鲜度过滤。 */
    INCLUDE_ALL;

    public static FreshnessPolicy parseOrDefault(String raw, FreshnessPolicy fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return FreshnessPolicy.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }
}

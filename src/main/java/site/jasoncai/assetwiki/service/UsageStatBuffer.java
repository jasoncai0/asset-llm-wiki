package site.jasoncai.assetwiki.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.domain.AssetNodeUsageStatEntity;
import site.jasoncai.assetwiki.mapper.AssetNodeUsageStatMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 防线 4 配套：无锁内存聚合访问热度缓冲器。
 * 在线读路径（L1 激活、L2 读取、范围搜索）仅递增内存 LongAdder，零 DB 写；
 * 后台定时每 60s 批量 UPSERT 到独立表 asset_node_usage_stat，供僵尸草稿识别使用。
 */
@Service
public class UsageStatBuffer {

    private static final Logger log = LoggerFactory.getLogger(UsageStatBuffer.class);

    private record Key(long tenantId, long nodeId) {
    }

    private static final class Bucket {
        final LongAdder count = new LongAdder();
        volatile LocalDateTime lastAccessedAt = LocalDateTime.now(ZoneOffset.UTC);
    }

    private final ConcurrentHashMap<Key, Bucket> buffer = new ConcurrentHashMap<>();
    private final AssetNodeUsageStatMapper usageStatMapper;
    private final TransactionTemplate txTemplate;

    public UsageStatBuffer(AssetNodeUsageStatMapper usageStatMapper, TransactionTemplate txTemplate) {
        this.usageStatMapper = usageStatMapper;
        this.txTemplate = txTemplate;
    }

    public void recordHit(long tenantId, long nodeId) {
        if (tenantId <= 0 || nodeId <= 0) {
            return;
        }
        Bucket bucket = buffer.computeIfAbsent(new Key(tenantId, nodeId), k -> new Bucket());
        bucket.count.increment();
        bucket.lastAccessedAt = LocalDateTime.now(ZoneOffset.UTC);
    }

    public void recordHits(long tenantId, List<Long> nodeIds) {
        if (tenantId <= 0 || nodeIds == null || nodeIds.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        for (Long nodeId : nodeIds) {
            if (nodeId != null && nodeId > 0) {
                Bucket bucket = buffer.computeIfAbsent(new Key(tenantId, nodeId), k -> new Bucket());
                bucket.count.increment();
                bucket.lastAccessedAt = now;
            }
        }
    }

    @Scheduled(fixedDelayString = "${asset-wiki.anti-rot.usage-stat.flush-interval-ms:60000}")
    public void scheduledFlush() {
        flushNow();
    }

    public int flushNow() {
        if (buffer.isEmpty()) {
            return 0;
        }
        List<AssetNodeUsageStatEntity> batch = new ArrayList<>();
        for (Map.Entry<Key, Bucket> entry : buffer.entrySet()) {
            long delta = entry.getValue().count.sumThenReset();
            if (delta <= 0) {
                continue;
            }
            AssetNodeUsageStatEntity stat = new AssetNodeUsageStatEntity();
            stat.setTenantId(entry.getKey().tenantId());
            stat.setNodeId(entry.getKey().nodeId());
            stat.setHitCountTotal(delta);
            stat.setHitCount30d((int) Math.min(Integer.MAX_VALUE, delta));
            stat.setLastAccessedAt(entry.getValue().lastAccessedAt);
            batch.add(stat);
        }
        if (batch.isEmpty()) {
            return 0;
        }
        try {
            txTemplate.executeWithoutResult(status -> {
                for (List<AssetNodeUsageStatEntity> chunk : BatchUtils.partition(batch, BatchUtils.DEFAULT_BATCH_SIZE)) {
                    usageStatMapper.batchUpsertHits(chunk);
                }
            });
            return batch.size();
        } catch (Exception ex) {
            log.warn("Flush asset_node_usage_stat failed for {} nodes: {}", batch.size(), ex.getMessage());
            return 0;
        }
    }
}

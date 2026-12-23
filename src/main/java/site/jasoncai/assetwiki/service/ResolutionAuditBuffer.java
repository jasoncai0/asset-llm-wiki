package site.jasoncai.assetwiki.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.mapper.AssetResolutionLogMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * V4 指称解析异步有界审计缓冲器：
 * identify 热路径仅向有界内存队列投递事件（零同步 DB 写，队列满则丢弃保可用），
 * 后台定时或测试显式 flushNow() 批量落入 asset_resolution_log 与 asset_resolution_candidate。
 */
@Service
public class ResolutionAuditBuffer {

    private static final Logger log = LoggerFactory.getLogger(ResolutionAuditBuffer.class);
    private static final int QUEUE_CAPACITY = 2048;

    private record AuditRecord(
            long tenantId,
            String principalKey,
            String query,
            BrandDtos.IdentifyResponse response,
            int latencyMs,
            String embeddingModel
    ) {
    }

    private final ArrayBlockingQueue<AuditRecord> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AssetResolutionLogMapper logMapper;
    private final TransactionTemplate txTemplate;

    public ResolutionAuditBuffer(AssetResolutionLogMapper logMapper, TransactionTemplate txTemplate) {
        this.logMapper = logMapper;
        this.txTemplate = txTemplate;
    }

    public void enqueue(long tenantId,
                        String principalKey,
                        String query,
                        BrandDtos.IdentifyResponse response,
                        int latencyMs,
                        String embeddingModel) {
        if (tenantId <= 0 || response == null) {
            return;
        }
        queue.offer(new AuditRecord(tenantId, principalKey, query, response, latencyMs, embeddingModel));
    }

    @Scheduled(fixedDelayString = "${asset-wiki.recall.audit-flush-interval-ms:10000}")
    public void scheduledFlush() {
        flushNow();
    }

    public int flushNow() {
        List<AuditRecord> drained = new ArrayList<>(100);
        queue.drainTo(drained, 100);
        if (drained.isEmpty()) {
            return 0;
        }
        try {
            txTemplate.executeWithoutResult(status -> {
                for (AuditRecord rec : drained) {
                    AssetResolutionLogMapper.LogEntry entry = new AssetResolutionLogMapper.LogEntry();
                    entry.setTenantId(rec.tenantId());
                    entry.setPrincipalKey(rec.principalKey() != null ? rec.principalKey() : "");
                    entry.setSessionHint("");
                    String safeQuery = rec.query() != null ? rec.query() : "";
                    entry.setQueryHash(sha256(safeQuery));
                    entry.setQueryExcerpt(safeQuery.length() > 250 ? safeQuery.substring(0, 250) : safeQuery);
                    entry.setResultMode(mapMode(rec.response().resolution()));
                    entry.setResolvedNodeId(rec.response().resolvedNodeId());
                    double top = rec.response().confidence();
                    double second = rec.response().candidates().size() > 1
                            ? rec.response().candidates().get(1).score() : 0.0;
                    entry.setTopScore(dec(top));
                    entry.setScoreMargin(dec(Math.max(0.0, top - second)));
                    entry.setEmbeddingProvider("local");
                    entry.setEmbeddingModel(rec.embeddingModel() != null ? rec.embeddingModel() : "");
                    entry.setLatencyMs(Math.max(0, rec.latencyMs()));
                    logMapper.insertLog(entry);

                    List<BrandDtos.CandidateBrand> cands = rec.response().candidates();
                    if (entry.getId() != null && !cands.isEmpty()) {
                        List<AssetResolutionLogMapper.CandidateEntry> candEntries = new ArrayList<>(Math.min(5, cands.size()));
                        for (int i = 0; i < cands.size() && i < 5; i++) {
                            BrandDtos.CandidateBrand c = cands.get(i);
                            candEntries.add(new AssetResolutionLogMapper.CandidateEntry(
                                    entry.getId(),
                                    c.nodeId(),
                                    i + 1,
                                    dec(c.aliasHit() ? 0.0 : c.score()),
                                    dec(c.score()),
                                    c.aliasHit() ? 1 : 0,
                                    0
                            ));
                        }
                        logMapper.batchInsertCandidates(candEntries);
                    }
                }
            });
            return drained.size();
        } catch (Exception ex) {
            log.warn("Flush asset_resolution_log failed for {} entries: {}", drained.size(), ex.getMessage());
            return 0;
        }
    }

    private static int mapMode(String resolution) {
        if ("LOCKED".equals(resolution)) return 1;
        if ("AMBIGUOUS".equals(resolution)) return 2;
        if ("FALLBACK".equals(resolution)) return 4;
        return 3;
    }

    private static BigDecimal dec(double v) {
        return BigDecimal.valueOf(Math.max(0.0, Math.min(9.99999, v))).setScale(5, RoundingMode.HALF_UP);
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "0".repeat(64);
        }
    }
}

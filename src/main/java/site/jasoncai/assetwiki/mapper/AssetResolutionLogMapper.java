package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;

/** V4 指称解析审计日志与 Top-5 候选明细 Mapper，由异步有界队列批量落库。 */
@Mapper
public interface AssetResolutionLogMapper {

    class LogEntry {
        private Long id;
        private Long tenantId;
        private String principalKey;
        private String sessionHint;
        private String queryHash;
        private String queryExcerpt;
        private Integer resultMode;
        private Long resolvedNodeId;
        private BigDecimal topScore;
        private BigDecimal scoreMargin;
        private String embeddingProvider;
        private String embeddingModel;
        private Integer latencyMs;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public Long getTenantId() { return tenantId; }
        public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
        public String getPrincipalKey() { return principalKey; }
        public void setPrincipalKey(String principalKey) { this.principalKey = principalKey; }
        public String getSessionHint() { return sessionHint; }
        public void setSessionHint(String sessionHint) { this.sessionHint = sessionHint; }
        public String getQueryHash() { return queryHash; }
        public void setQueryHash(String queryHash) { this.queryHash = queryHash; }
        public String getQueryExcerpt() { return queryExcerpt; }
        public void setQueryExcerpt(String queryExcerpt) { this.queryExcerpt = queryExcerpt; }
        public Integer getResultMode() { return resultMode; }
        public void setResultMode(Integer resultMode) { this.resultMode = resultMode; }
        public Long getResolvedNodeId() { return resolvedNodeId; }
        public void setResolvedNodeId(Long resolvedNodeId) { this.resolvedNodeId = resolvedNodeId; }
        public BigDecimal getTopScore() { return topScore; }
        public void setTopScore(BigDecimal topScore) { this.topScore = topScore; }
        public BigDecimal getScoreMargin() { return scoreMargin; }
        public void setScoreMargin(BigDecimal scoreMargin) { this.scoreMargin = scoreMargin; }
        public String getEmbeddingProvider() { return embeddingProvider; }
        public void setEmbeddingProvider(String embeddingProvider) { this.embeddingProvider = embeddingProvider; }
        public String getEmbeddingModel() { return embeddingModel; }
        public void setEmbeddingModel(String embeddingModel) { this.embeddingModel = embeddingModel; }
        public Integer getLatencyMs() { return latencyMs; }
        public void setLatencyMs(Integer latencyMs) { this.latencyMs = latencyMs; }
    }

    record CandidateEntry(
            long logId,
            long nodeId,
            int rankNo,
            BigDecimal cosineScore,
            BigDecimal rrfScore,
            int aliasHit,
            int assetHit
    ) {
    }

    @Insert("""
            INSERT INTO asset_resolution_log (
                tenant_id, principal_key, session_hint, query_hash, query_excerpt,
                result_mode, resolved_node_id, top_score, score_margin,
                embedding_provider, embedding_model, latency_ms
            ) VALUES (
                #{tenantId}, #{principalKey}, #{sessionHint}, #{queryHash}, #{queryExcerpt},
                #{resultMode}, #{resolvedNodeId}, #{topScore}, #{scoreMargin},
                #{embeddingProvider}, #{embeddingModel}, #{latencyMs}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertLog(LogEntry entry);

    @Insert("""
            <script>
            INSERT INTO asset_resolution_candidate (
                log_id, node_id, rank_no, cosine_score, rrf_score, alias_hit, asset_hit
            ) VALUES
            <foreach collection="candidates" item="c" separator=",">
                (#{c.logId}, #{c.nodeId}, #{c.rankNo}, #{c.cosineScore}, #{c.rrfScore}, #{c.aliasHit}, #{c.assetHit})
            </foreach>
            </script>
            """)
    int batchInsertCandidates(@Param("candidates") List<CandidateEntry> candidates);
}

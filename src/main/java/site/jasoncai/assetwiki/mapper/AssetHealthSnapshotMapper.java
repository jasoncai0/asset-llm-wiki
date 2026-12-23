package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import site.jasoncai.assetwiki.domain.AssetHealthSnapshotEntity;

import java.util.List;

/** 租户知识健康度快照 Mapper。 */
@Mapper
public interface AssetHealthSnapshotMapper {

    @Insert("""
            INSERT INTO asset_health_snapshot (
                tenant_id, snapshot_type, health_score, total_active_nodes,
                fresh_nodes, stale_nodes, conflict_nodes, expired_nodes,
                quarantined_nodes, draft_artifact_nodes, compiler_drift_nodes, open_high_issues
            ) VALUES (
                #{tenantId}, #{snapshotType}, #{healthScore}, #{totalActiveNodes},
                #{freshNodes}, #{staleNodes}, #{conflictNodes}, #{expiredNodes},
                #{quarantinedNodes}, #{draftArtifactNodes}, #{compilerDriftNodes}, #{openHighIssues}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertSnapshot(AssetHealthSnapshotEntity entity);

    @Select("""
            SELECT id, tenant_id, snapshot_type, health_score, total_active_nodes,
                   fresh_nodes, stale_nodes, conflict_nodes, expired_nodes,
                   quarantined_nodes, draft_artifact_nodes, compiler_drift_nodes,
                   open_high_issues, created_at
            FROM asset_health_snapshot
            WHERE tenant_id = #{tenantId}
            ORDER BY id DESC
            LIMIT #{limit}
            """)
    List<AssetHealthSnapshotEntity> selectRecentByTenant(@Param("tenantId") long tenantId,
                                                         @Param("limit") int limit);
}

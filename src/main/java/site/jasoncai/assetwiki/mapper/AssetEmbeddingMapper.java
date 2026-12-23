package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** V4 asset_embedding 向量派生数据读写 Mapper（仅按租户+类型批量读写，不做在线全表扫描）。 */
@Mapper
public interface AssetEmbeddingMapper {

    record EmbeddingRow(
            Long id,
            Long tenantId,
            Long nodeId,
            Integer embeddingKind,
            String embeddingModel,
            Integer embeddingDim,
            byte[] vector,
            String contentHash
    ) {
    }

    @Insert("""
            INSERT INTO asset_embedding (
                tenant_id, node_id, embedding_kind, embedding_model, embedding_dim, vector, content_hash, index_version
            ) VALUES (
                #{tenantId}, #{nodeId}, #{embeddingKind}, #{embeddingModel}, #{embeddingDim}, #{vector}, #{contentHash}, 1
            )
            ON DUPLICATE KEY UPDATE
                embedding_dim = VALUES(embedding_dim),
                vector = VALUES(vector),
                content_hash = VALUES(content_hash),
                index_version = index_version + 1,
                updated_at = CURRENT_TIMESTAMP(3)
            """)
    int upsertEmbedding(@Param("tenantId") long tenantId,
                        @Param("nodeId") long nodeId,
                        @Param("embeddingKind") int embeddingKind,
                        @Param("embeddingModel") String embeddingModel,
                        @Param("embeddingDim") int embeddingDim,
                        @Param("vector") byte[] vector,
                        @Param("contentHash") String contentHash);

    @Select("""
            SELECT id, tenant_id, node_id, embedding_kind, embedding_model, embedding_dim, vector, content_hash
            FROM asset_embedding
            WHERE tenant_id = #{tenantId}
              AND embedding_kind = #{embeddingKind}
              AND embedding_model = #{embeddingModel}
            ORDER BY node_id ASC
            LIMIT #{limit}
            """)
    List<EmbeddingRow> selectByTenantAndKind(@Param("tenantId") long tenantId,
                                             @Param("embeddingKind") int embeddingKind,
                                             @Param("embeddingModel") String embeddingModel,
                                             @Param("limit") int limit);
}

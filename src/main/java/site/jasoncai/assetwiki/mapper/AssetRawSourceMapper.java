package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import site.jasoncai.assetwiki.domain.AssetRawSourceEntity;

/** asset_raw_source 原始资料读写：按租户幂等键查询与按 id 读取。 */
@Mapper
public interface AssetRawSourceMapper {

    @Insert("""
            INSERT INTO asset_raw_source (
                tenant_id, target_node_id, idempotency_key, source_name,
                mime_type, content_sha256, raw_text, deleted_at, created_by
            ) VALUES (
                #{tenantId}, #{targetNodeId}, #{idempotencyKey}, #{sourceName},
                #{mimeType}, #{contentSha256}, #{rawText}, 0, #{createdBy}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertRaw(AssetRawSourceEntity entity);

    @Select("""
            SELECT id, tenant_id, target_node_id, idempotency_key, source_name,
                   mime_type, content_sha256, raw_text, deleted_at, created_by, created_at
            FROM asset_raw_source
            WHERE tenant_id = #{tenantId} AND idempotency_key = #{idempotencyKey}
            """)
    AssetRawSourceEntity selectByIdempotencyKey(@Param("tenantId") long tenantId,
                                                @Param("idempotencyKey") String idempotencyKey);

    @Select("""
            SELECT id, tenant_id, target_node_id, idempotency_key, source_name,
                   mime_type, content_sha256, raw_text, deleted_at, created_by, created_at
            FROM asset_raw_source
            WHERE tenant_id = #{tenantId} AND id = #{id} AND deleted_at = 0
            """)
    AssetRawSourceEntity selectById(@Param("tenantId") long tenantId,
                                    @Param("id") long id);
}

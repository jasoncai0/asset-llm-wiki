package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import site.jasoncai.assetwiki.domain.AssetWikiLogEntity;

import java.util.List;

/** asset_wiki_log 只追加日志：按租户倒序取最近日志。 */
@Mapper
public interface AssetWikiLogMapper {

    @Insert("""
            INSERT INTO asset_wiki_log (tenant_id, node_id, action_type, actor, summary)
            VALUES (#{tenantId}, #{nodeId}, #{actionType}, #{actor}, #{summary})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertLog(AssetWikiLogEntity entity);

    @Select("""
            SELECT id, tenant_id, node_id, action_type, actor, summary, created_at
            FROM asset_wiki_log
            WHERE tenant_id = #{tenantId}
            ORDER BY id DESC
            LIMIT #{limit}
            """)
    List<AssetWikiLogEntity> selectRecentLogs(@Param("tenantId") long tenantId,
                                              @Param("limit") int limit);
}

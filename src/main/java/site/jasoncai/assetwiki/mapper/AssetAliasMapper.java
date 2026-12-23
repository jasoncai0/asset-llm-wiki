package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetAliasEntity;

import java.util.List;

@Mapper
public interface AssetAliasMapper {

    int batchInsertIgnore(List<AssetAliasEntity> aliases);

    List<AssetAliasEntity> selectActiveByNormalized(@Param("tenantId") long tenantId,
                                                    @Param("normalizedAliases") List<String> normalizedAliases);

    List<AssetAliasEntity> selectActiveBrandAliasesByTenant(@Param("tenantId") long tenantId,
                                                            @Param("limit") int limit);

    List<AssetAliasEntity> selectByNode(@Param("tenantId") long tenantId,
                                        @Param("nodeId") long nodeId,
                                        @Param("targetKind") int targetKind);

    List<AssetAliasEntity> selectActiveByNodes(@Param("tenantId") long tenantId,
                                               @Param("nodeIds") List<Long> nodeIds,
                                               @Param("targetKind") int targetKind);

    int softDeleteByNode(@Param("tenantId") long tenantId,
                         @Param("nodeId") long nodeId,
                         @Param("targetKind") int targetKind);
}

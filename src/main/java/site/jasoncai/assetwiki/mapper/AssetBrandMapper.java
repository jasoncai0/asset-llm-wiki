package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetBrandEntity;
import site.jasoncai.assetwiki.domain.AssetBrandProfileEntity;

import java.util.List;

@Mapper
public interface AssetBrandMapper {

    int insertBrand(AssetBrandEntity entity);

    AssetBrandEntity selectByNode(@Param("tenantId") long tenantId,
                                  @Param("nodeId") long nodeId);

    List<AssetBrandEntity> selectByNodeIds(@Param("tenantId") long tenantId,
                                           @Param("nodeIds") List<Long> nodeIds);

    List<AssetBrandEntity> selectByTenant(@Param("tenantId") long tenantId);

    int upsertProfile(AssetBrandProfileEntity entity);

    AssetBrandProfileEntity selectProfile(@Param("tenantId") long tenantId,
                                          @Param("nodeId") long nodeId);

    List<AssetBrandProfileEntity> selectProfilesByNodeIds(@Param("tenantId") long tenantId,
                                                          @Param("nodeIds") List<Long> nodeIds);

    int softDeleteBrand(@Param("tenantId") long tenantId,
                        @Param("nodeId") long nodeId);

    int softDeleteProfile(@Param("tenantId") long tenantId,
                          @Param("nodeId") long nodeId);
}

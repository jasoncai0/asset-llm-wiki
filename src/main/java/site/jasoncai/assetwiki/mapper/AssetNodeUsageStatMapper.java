package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetNodeUsageStatEntity;

import java.util.List;

/** 资产访问热度统计 Mapper：支持内存聚合后的批量 UPSERT 与巡检批量读取。 */
@Mapper
public interface AssetNodeUsageStatMapper {

    int batchUpsertHits(@Param("items") List<AssetNodeUsageStatEntity> items);

    List<AssetNodeUsageStatEntity> selectByNodeIds(@Param("tenantId") long tenantId,
                                                   @Param("nodeIds") List<Long> nodeIds);
}

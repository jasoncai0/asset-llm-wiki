package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetNodeContentEntity;

import java.util.List;

@Mapper
public interface AssetNodeContentMapper {

    /**
     * L1 激活：只查 l1_outline 等元数据，绝对不带 MEDIUMTEXT 类型的 l2_compiled_md，
     * 控制每次激活返回的数据量。
     */
    List<AssetNodeContentEntity> selectL1OutlineByNodeIds(@Param("tenantId") long tenantId,
                                                          @Param("nodeIds") List<Long> nodeIds);

    /**
     * 巡检与编译漂移校验专用：只投影元数据列，物理不加载 TEXT l1_outline 与 MEDIUMTEXT l2_compiled_md。
     */
    List<AssetNodeContentEntity> selectContentMetaByNodeIds(@Param("tenantId") long tenantId,
                                                            @Param("nodeIds") List<Long> nodeIds);

    /**
     * L2 执行：仅对明确命中的目标节点读取完整编译 Markdown。
     */
    AssetNodeContentEntity selectFullByNodeId(@Param("tenantId") long tenantId,
                                              @Param("nodeId") long nodeId);

    List<AssetNodeContentEntity> selectFullByNodeIds(@Param("tenantId") long tenantId,
                                                     @Param("nodeIds") List<Long> nodeIds);

    int upsertContent(AssetNodeContentEntity entity);
}

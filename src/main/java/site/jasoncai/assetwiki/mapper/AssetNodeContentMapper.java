package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetNodeContentEntity;

import java.util.List;

@Mapper
public interface AssetNodeContentMapper {

    /**
     * Progressive Loading L1: explicitly selects ONLY l1_outline metadata,
     * never pulling MEDIUMTEXT l2_compiled_md across the wire during Activation!
     */
    List<AssetNodeContentEntity> selectL1OutlineByNodeIds(@Param("tenantId") long tenantId,
                                                          @Param("nodeIds") List<Long> nodeIds);

    /**
     * Progressive Loading L2: fetches full compiled Markdown for targeted Execution node(s).
     */
    AssetNodeContentEntity selectFullByNodeId(@Param("tenantId") long tenantId,
                                              @Param("nodeId") long nodeId);

    List<AssetNodeContentEntity> selectFullByNodeIds(@Param("tenantId") long tenantId,
                                                     @Param("nodeIds") List<Long> nodeIds);

    int upsertContent(AssetNodeContentEntity entity);
}

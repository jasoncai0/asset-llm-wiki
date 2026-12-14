package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;

import java.util.List;

/** asset_wiki_link 关系边读写：出边按 source 整体软删后批量重建，双向读取使用 UNION 索引查询。 */
@Mapper
public interface AssetWikiLinkMapper {

    int softDeleteOutgoingBySource(@Param("tenantId") long tenantId,
                                   @Param("sourceNodeId") long sourceNodeId,
                                   @Param("deletedAt") long deletedAt);

    int batchInsertLinks(@Param("links") List<AssetWikiLinkEntity> links);

    List<AssetWikiLinkEntity> selectBidirectionalByNodeIds(@Param("tenantId") long tenantId,
                                                           @Param("nodeIds") List<Long> nodeIds,
                                                           @Param("limit") int limit);

    List<AssetWikiLinkEntity> selectIncomingByTargetId(@Param("tenantId") long tenantId,
                                                       @Param("targetNodeId") long targetNodeId,
                                                       @Param("limit") int limit);

    List<AssetWikiLinkEntity> selectTenantLinksKeyset(@Param("tenantId") long tenantId,
                                                      @Param("afterId") long afterId,
                                                      @Param("limit") int limit);
}

package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;

import java.util.List;

/** asset_wiki_link 关系边读写：出边按 source 整体软删后批量重建，双向读取使用 UNION 索引查询。 */
@Mapper
public interface AssetWikiLinkMapper {

    int softDeleteCompilerOutgoingBySource(@Param("tenantId") long tenantId,
                                           @Param("sourceNodeId") long sourceNodeId,
                                           @Param("deletedAt") long deletedAt);

    int insertIgnoreLink(AssetWikiLinkEntity link);

    AssetWikiLinkEntity selectActiveBySourceTargetType(@Param("tenantId") long tenantId,
                                                       @Param("sourceNodeId") long sourceNodeId,
                                                       @Param("targetNodeId") long targetNodeId,
                                                       @Param("linkType") int linkType);

    int batchInsertLinks(@Param("links") List<AssetWikiLinkEntity> links);

    List<AssetWikiLinkEntity> selectBidirectionalByNodeIds(@Param("tenantId") long tenantId,
                                                           @Param("nodeIds") List<Long> nodeIds,
                                                           @Param("limit") int limit);

    List<AssetWikiLinkEntity> selectIncomingByTargetId(@Param("tenantId") long tenantId,
                                                       @Param("targetNodeId") long targetNodeId,
                                                       @Param("limit") int limit);

    List<AssetWikiLinkEntity> selectIncomingDependencyByTargetIds(@Param("tenantId") long tenantId,
                                                                  @Param("targetNodeIds") List<Long> targetNodeIds,
                                                                  @Param("limit") int limit);

    List<AssetWikiLinkEntity> selectTenantLinksKeyset(@Param("tenantId") long tenantId,
                                                      @Param("afterId") long afterId,
                                                      @Param("limit") int limit);

    int softDeleteByIds(@Param("tenantId") long tenantId,
                        @Param("ids") List<Long> ids,
                        @Param("deletedAt") long deletedAt);

    List<Long> selectSupersededTargetIds(@Param("tenantId") long tenantId,
                                         @Param("limit") int limit);
}

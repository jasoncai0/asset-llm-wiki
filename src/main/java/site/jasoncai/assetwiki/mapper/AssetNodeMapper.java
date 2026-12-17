package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;

import java.util.List;

/** asset_node 读写：所有查询显式带 tenant_id，使用 keyset 分页、批量 IN 与乐观锁版本更新。 */
@Mapper
public interface AssetNodeMapper {

    int insertNode(AssetNodeEntity entity);

    int updateMaterializedPath(@Param("tenantId") long tenantId,
                               @Param("id") long id,
                               @Param("materializedPath") String materializedPath);

    AssetNodeEntity selectById(@Param("tenantId") long tenantId,
                               @Param("id") long id);

    AssetNodeEntity selectBySlug(@Param("tenantId") long tenantId,
                                 @Param("slug") String slug);

    List<AssetNodeEntity> selectByIds(@Param("tenantId") long tenantId,
                                      @Param("ids") List<Long> ids);

    List<AssetNodeEntity> selectBySlugs(@Param("tenantId") long tenantId,
                                        @Param("slugs") List<String> slugs);

    List<AssetNodeEntity> selectTenantCatalogKeyset(@Param("tenantId") long tenantId,
                                                    @Param("afterId") long afterId,
                                                    @Param("limit") int limit);

    List<AssetNodeEntity> selectSubtreesCatalogKeyset(@Param("tenantId") long tenantId,
                                                      @Param("prefixes") List<String> prefixes,
                                                      @Param("afterId") long afterId,
                                                      @Param("limit") int limit);

    int markPendingCompileWithVersion(@Param("tenantId") long tenantId,
                                      @Param("id") long id,
                                      @Param("latestRawId") long latestRawId,
                                      @Param("updatedBy") String updatedBy,
                                      @Param("expectedVersion") int expectedVersion);

    int updateCompiledWithVersion(@Param("tenantId") long tenantId,
                                  @Param("id") long id,
                                  @Param("compileStatus") int compileStatus,
                                  @Param("l0Summary") String l0Summary,
                                  @Param("primaryColorHex") String primaryColorHex,
                                  @Param("tokenL0") int tokenL0,
                                  @Param("tokenL1") int tokenL1,
                                  @Param("tokenL2") int tokenL2,
                                  @Param("updatedBy") String updatedBy,
                                  @Param("expectedVersion") int expectedVersion);

    int batchUpdateStatus(@Param("tenantId") long tenantId,
                          @Param("ids") List<Long> ids,
                          @Param("compileStatus") int compileStatus,
                          @Param("updatedBy") String updatedBy);

    int updateStatusWithVersion(@Param("tenantId") long tenantId,
                                @Param("id") long id,
                                @Param("compileStatus") int compileStatus,
                                @Param("updatedBy") String updatedBy,
                                @Param("expectedVersion") int expectedVersion);

    int softDeleteNodeWithVersion(@Param("tenantId") long tenantId,
                                  @Param("id") long id,
                                  @Param("deletedAt") long deletedAt,
                                  @Param("updatedBy") String updatedBy,
                                  @Param("expectedVersion") int expectedVersion);

    int batchRestoreStaleToVerified(@Param("tenantId") long tenantId,
                                    @Param("ids") List<Long> ids,
                                    @Param("updatedBy") String updatedBy);
}
